/*
 * Motor USB audio EXCLUSIVO (estilo UAPP) para TOFF — sin root.
 *
 * By-passa AudioFlinger/MediaCodec: habla directo con el DAC USB (UAC1/UAC2)
 * vía usbdevfs (ioctls sobre el fd de UsbDeviceConnection) con transferencias
 * ISÓCRONAS. Recibe PCM int32 (left-aligned, de dr_flac) desde el hilo de
 * escritura de PlaybackEngine, lo mete en un ring buffer SPSC lock-free, y un
 * hilo isócrono lo empaqueta al formato exacto del DAC (S16_LE / S24_3LE /
 * S32_LE) y lo envía en un pool de URBs.
 *
 * Parseo UAC + selección de alternate setting + empaquetado: lógica pura en
 * toff_pure.h (testeada en host). Frecuencia: SET_CUR al Clock Source (UAC2,
 * 4 bytes LE) o al endpoint OUT (UAC1, 3 bytes LE) vía USBDEVFS_CONTROL.
 * Alternate setting: USBDEVFS_SETINTERFACE.
 *
 * Clase JNI: com.amlouwu7.toff.audio.UsbDirectBackend
 */
#include <jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <time.h>
#include <sys/ioctl.h>
#include <sys/resource.h> /* setpriority: prioridad del hilo isócrono */
#include "third_party/toff_usbdevfs.h"

#include "toff_pure.h"

#define TAG "UsbAudioEngine"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

#define MAX_URBS 20
#define ISO_PACKETS_PER_URB 16

/* UAC control: request type/class-specific + selectors */
#define RT_CLASS_IFACE_OUT 0x21 /* host->device, class, interface (UAC2 AC) */
#define RT_CLASS_EP_OUT 0x22    /* host->device, class, endpoint (UAC1 EP) */
#define RT_CLASS_IFACE_IN 0xA1  /* device->host, class, interface */
#define RT_CLASS_EP_IN 0xA2     /* device->host, class, endpoint */
#define REQ_SET_CUR 0x01
#define REQ_GET_CUR 0x01
#define CT_AUDIO 0x01  /* control selector: Audio Clock (Sample Freq) */
#define CT_FEATURE 0x02 /* (reservado) */
#define FU_MUTE_CONTROL 0x01 /* control selector: Feature Unit Mute */
#define FU_MASTER_VOLUME 0x02 /* control selector: Feature Unit Volume */

namespace {

typedef struct {
    /* usbdevfs_urb + iso_frame_desc[numPackets] contiguos (el flexible array
     * del struct debe ir al final: se asigna un bloque único). */
    uint8_t *urbMem;
    struct usbdevfs_urb *urb;
    uint8_t *buffer;   /* datos PCM empaquetados */
    int buffer_length;
    int numPackets;
    int active;
} Urb;

struct Engine {
    int fd; /* fd usbdevfs (dup propio) */
    int epOut;
    int epInFeedback;
    int isAsync;
    int sampleRate;
    int channels;
    int bitDepthSrc;
    ToffPcmFormat fmt; /* formato PCM del DAC */
    int sampleBytes;
    int bytesPerFrame;
    int altSetting;
    int ifaceNumber;      /* interfaz streaming (SETINTERFACE) */
    int audioControlIface;/* interfaz AudioControl (wIndex SET_CUR reloj UAC2) */
    int clockSourceId;
    int featureUnitId;
    int isUac2;
    int maxPacketSize;
    int bInterval;
    int microframeUs;
    int isHighSpeed;

    /* Ring buffer SPSC en MUESTRAS int32 (frames × canales interleaved, cap
     * potencia de 2 >= ringFrames * channels). nativeWrite empuja samples;
     * el hilo iso extrae wantFrames * channels y divide entre channels. */
    int32_t *ringBuf;
    uint32_t ringCap;
    atomic_uint ringRead;  /* consume hilo iso (en samples) */
    atomic_uint ringWrite; /* produce nativeWrite (en samples) */

    /* Fade de software (~8 ms) y flush de seek/cambio de pista: el hilo iso
     * aplica la rampa de ganancia y descarta el ring al ver un flushSeq nuevo. */
    atomic_int gainTargetQ16; /* 0..256 (256 = ganancia unidad) */
    atomic_int gainCurQ16;    /* ganancia aplicada actualmente */
    atomic_uint flushSeq;     /* lo incrementa nativeFlush() */
    atomic_uint flushApplied; /* último flushSeq aplicado por el hilo iso */
    atomic_long minSeekGen;   /* generación mínima aceptada (aborta writes viejos) */

    Urb urbs[MAX_URBS];
    int numUrbs;
    pthread_t isoThread;
    atomic_int running;
    atomic_int stopRequested;
    atomic_int initDone;    /* 1 al terminar el submit inicial de URBs */
    atomic_int urbActive;   /* URBs submitidos y en vuelo ahora mismo */

    atomic_long underruns;
    atomic_long framesSent; /* siempre en FRAMES (= samples / channels) */
    atomic_long urbErrors;
    atomic_long submitted; /* URBs submitidos (inicial + re-submit) */
    atomic_long reaped;    /* URBs completados (reapeados) */
    atomic_int clockRateReported;
    atomic_int lastErrno;

    /* Telemetría POR OPERACIÓN (no se mezclan los errnos entre llamadas). */
    int errSetIf;    /* errno de USBDEVFS_SETINTERFACE */
    int errSetRate;  /* errno del SET_CUR de frecuencia */
    int errGetRate;  /* errno del GET_CUR de frecuencia */
    int getRateHz;   /* frecuencia que devolvió GET_CUR */
    int errUrb;      /* último errno/status de URB */
    int subslot;     /* bSubslotSize del alternate setting activo */
    int lastMuteOk;  /* transmisiones Mute=0 aceptadas por el FU (0..3) */
    int lastVolOk;   /* transmisiones Volume aceptadas por el FU (0..3) */

    ToffFrameAccumulator acc;
    double framesPerUrbExact;
    int framesPerUrbNominal;

    /* Cadencia EXACTA por paquete iso (framesPerUrbExact / numPackets) y su
     * acumulador fraccional persistente: el reparto por paquete no depende del
     * reloj de pared (44.1 kHz => 44/45 alternados siempre en el mismo patrón).
     * fpuMinSent/fpuMaxSent: min/max de frames por URB enviados (diagnóstico
     * «Info USB»: a 96 kHz debe clavarse en 192/192 sin jitter). */
    double framesPerPacketExact;
    double packetAcc;
    int fpuMinSent;
    int fpuMaxSent;
};

/* Último error de nativeStart (visible en «Info USB» sin logcat). */
static pthread_mutex_t g_startErrMutex = PTHREAD_MUTEX_INITIALIZER;
static char g_lastStartError[768] = "—";

static void set_start_error(const char *fmt, ...) {
    char tmp[sizeof(g_lastStartError)];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(tmp, sizeof(tmp), fmt, ap);
    va_end(ap);
    tmp[sizeof(tmp) - 1] = '\0';
    pthread_mutex_lock(&g_startErrMutex);
    memcpy(g_lastStartError, tmp, sizeof(g_lastStartError));
    pthread_mutex_unlock(&g_startErrMutex);
}

/* Libera el pool de URBs (memoria compartida con el kernel mientras el fd esté
 * abierto). SIEMPRE se llama DESPUÉS de close(e->fd): así usbfs ya mató y
 * reapeó cualquier URB pendiente y el kernel no volverá a tocar estos buffers. */
static void free_urbs(Engine *e) {
    if (!e) return;
    for (int i = 0; i < e->numUrbs; i++) {
        Urb &u = e->urbs[i];
        if (u.urbMem) {
            free(u.urbMem);
            u.urbMem = nullptr;
            u.urb = nullptr;
        }
        if (u.buffer) {
            free(u.buffer);
            u.buffer = nullptr;
        }
        u.active = 0;
    }
    atomic_store(&e->urbActive, 0);
}

/* Descarta y reapea todos los URBs pendientes antes de cambiar a alt=0 o
 * liberar buffers. Es crucial porque e->fd es un dup() del fd de
 * UsbDeviceConnection: close(e->fd) NO mata los URBs mientras Java mantenga
 * la conexión abierta. Solo debe llamarse desde iso_thread (dueño de URBs). */
static void drain_discarded_urbs(Engine *e) {
    if (!e || e->fd < 0) return;
    for (int i = 0; i < e->numUrbs; i++) {
        Urb &u = e->urbs[i];
        if (u.active && u.urb) {
            ioctl(e->fd, USBDEVFS_DISCARDURB, u.urb);
        }
    }
    int remaining = atomic_load(&e->urbActive);
    if (remaining < 0) remaining = 0;
    struct pollfd pfd;
    pfd.fd = e->fd;
    pfd.events = POLLIN;
    for (int guard = 0; guard < 50 && remaining > 0; guard++) {
        int progressed = 0;
        int fatalErr = 0;
        for (int k = 0; k < e->numUrbs; k++) {
            struct usbdevfs_urb *reaped = nullptr;
            int rr = ioctl(e->fd, USBDEVFS_REAPURBNDELAY, &reaped);
            if (rr != 0 || !reaped) {
                int err = errno;
                if (rr != 0 && err != EAGAIN && err != EINTR) {
                    fatalErr = err;
                }
                break;
            }
            progressed = 1;
            atomic_fetch_add(&e->reaped, 1);
            remaining--;
            for (int i = 0; i < e->numUrbs; i++) {
                if (e->urbs[i].urb == reaped) {
                    e->urbs[i].active = 0;
                    break;
                }
            }
        }
        if (fatalErr != 0) {
            LOGW("drain_discarded_urbs: REAP errno=%d (%s) con %d pendiente(s)",
                 fatalErr, strerror(fatalErr), remaining);
            break;
        }
        if (remaining <= 0) break;
        if (!progressed) {
            int pr = poll(&pfd, 1, 2);
            if (pr < 0 && errno != EINTR) break;
        }
    }
    for (int i = 0; i < e->numUrbs; i++) {
        e->urbs[i].active = 0;
    }
    atomic_store(&e->urbActive, remaining > 0 ? remaining : 0);
}

/* ---- Ring buffer SPSC lock-free (todo en SAMPLES int32, no en frames) ----
 * Un frame = channels muestras interleaved. ringCap es potencia de 2 y
 * ring_used/ring_free/ring_push/ring_pull cuentan MUESTRAS. */
static uint32_t ring_capacity(uint32_t samples) {
    uint32_t cap = 1024;
    while (cap < samples) cap <<= 1;
    return cap;
}
static inline uint32_t ring_used(const Engine *e) {
    uint32_t w = atomic_load_explicit(&e->ringWrite, memory_order_acquire);
    uint32_t r = atomic_load_explicit(&e->ringRead, memory_order_acquire);
    return (w - r) & (e->ringCap - 1);
}
static inline uint32_t ring_free(const Engine *e) {
    return e->ringCap - 1 - ring_used(e);
}
static int ring_push(Engine *e, const int32_t *src, int samples, unsigned gen) {
    if (atomic_load_explicit(&e->flushSeq, memory_order_acquire) != gen) return -3;
    if ((uint32_t)samples > ring_free(e)) {
        int waited = 0;
        while (ring_free(e) == 0 && waited < 300 && atomic_load(&e->running)) {
            if (atomic_load_explicit(&e->flushSeq, memory_order_acquire) != gen) return -3;
            usleep(1000);
            waited++;
        }
        if (atomic_load_explicit(&e->flushSeq, memory_order_acquire) != gen) return -3;
        if ((uint32_t)samples > ring_free(e)) samples = (int)ring_free(e);
        /* Nunca partir un frame por la mitad: el recorte por ring lleno baja a
         * múltiplo de channels (un frame a medias desalinearía TODO el stream:
         * ruido/click hasta el siguiente seek). Si free < 1 frame, devuelve 0 y
         * el writer reintenta cuando el iso drene. */
        if (e->channels > 1) samples -= samples % e->channels;
        if (samples <= 0) return 0;
    }
    uint32_t w = atomic_load_explicit(&e->ringWrite, memory_order_relaxed);
    for (int i = 0; i < samples; i++) {
        e->ringBuf[(w + (uint32_t)i) & (e->ringCap - 1)] = src[i];
    }
    /* Si llegó un flush durante la copia, no publicar muestras viejas. */
    if (atomic_load_explicit(&e->flushSeq, memory_order_acquire) != gen) return -3;
    atomic_store_explicit(&e->ringWrite, (w + (uint32_t)samples) & (e->ringCap - 1),
                          memory_order_release);
    return samples;
}
static int ring_pull(Engine *e, int32_t *dst, int samples) {
    uint32_t used = ring_used(e);
    if ((uint32_t)samples > used) samples = (int)used;
    if (samples <= 0) return 0;
    uint32_t r = atomic_load_explicit(&e->ringRead, memory_order_relaxed);
    for (int i = 0; i < samples; i++) {
        dst[i] = e->ringBuf[(r + (uint32_t)i) & (e->ringCap - 1)];
    }
    atomic_store_explicit(&e->ringRead, (r + (uint32_t)samples) & (e->ringCap - 1),
                          memory_order_release);
    return samples;
}

/* ---- Control transfer (SET_CUR frecuencia / volumen) ----
 * bRequestType explícito: UAC2 manda los controles al Clock Source con
 * recipient=interface (0x21/0xA1); UAC1 manda SET_CUR/GET_CUR de frecuencia
 * al ENDPOINT iso OUT con recipient=endpoint (0x22/0xA2, ver kernel
 * sound/usb/clock.c:set_sample_rate_v1). */
static int ctrl_transfer(Engine *e, int bRequestType, int bRequest, int wValue,
                         int wIndex, uint8_t *data, int len) {
    struct usbdevfs_ctrltransfer ct;
    memset(&ct, 0, sizeof(ct));
    ct.bRequestType = (uint8_t)bRequestType;
    ct.bRequest = (uint8_t)bRequest;
    ct.wValue = (uint16_t)wValue;
    ct.wIndex = (uint16_t)wIndex;
    ct.wLength = (uint16_t)len;
    ct.timeout = 1000;
    ct.data = data;
    /* Devuelve r (<0 = error); el caller captura errno en su campo propio
     * (no se mezcla un lastErrno global entre operaciones). */
    return ioctl(e->fd, USBDEVFS_CONTROL, &ct);
}

/* Control transfer de LECTURA (device->host): GET_CUR / GET_RANGE. */
static int ctrl_transfer_in(Engine *e, int bRequestType, int bRequest,
                            int wValue, int wIndex, uint8_t *data, int len) {
    struct usbdevfs_ctrltransfer ct;
    memset(&ct, 0, sizeof(ct));
    ct.bRequestType = (uint8_t)bRequestType;
    ct.bRequest = (uint8_t)bRequest;
    ct.wValue = (uint16_t)wValue;
    ct.wIndex = (uint16_t)wIndex;
    ct.wLength = (uint16_t)len;
    ct.timeout = 1000;
    ct.data = data;
    return ioctl(e->fd, USBDEVFS_CONTROL, &ct);
}

static int set_sample_rate(Engine *e, int rate) {
    uint8_t buf[4];
    int wValue, wIndex, dataLen, rtSet, rtGet;
    buf[0] = (uint8_t)(rate & 0xFF);
    buf[1] = (uint8_t)((rate >> 8) & 0xFF);
    buf[2] = (uint8_t)((rate >> 16) & 0xFF);
    int acIface = e->audioControlIface >= 0 ? e->audioControlIface : e->ifaceNumber;
    if (e->isUac2) {
        /* UAC2: Clock Source de la interfaz AudioControl, 4 bytes LE.
         * wValue = (CS_SAM_FREQ << 8) | ChannelNumber(0);
         * wIndex = (clockSourceId << 8) | audioControlIface. */
        buf[3] = (uint8_t)((rate >> 24) & 0xFF);
        wValue = (CT_AUDIO << 8) | 0;
        wIndex = ((e->clockSourceId & 0xFF) << 8) | (acIface & 0xFF);
        dataLen = 4;
        rtSet = RT_CLASS_IFACE_OUT; /* 0x21 */
        rtGet = RT_CLASS_IFACE_IN;  /* 0xA1 */
    } else {
        /* UAC1: el control de frecuencia vive en el ENDPOINT iso OUT:
         * bRequestType=0x22 (class + endpoint), wValue=(CS<<8)|0,
         * wIndex = dirección del endpoint, 3 bytes LE (kernel clock.c). */
        wValue = (CT_AUDIO << 8) | 0;
        wIndex = e->epOut & 0xFF;
        dataLen = 3;
        rtSet = RT_CLASS_EP_OUT; /* 0x22 */
        rtGet = RT_CLASS_EP_IN;  /* 0xA2 */
    }
    int r = ctrl_transfer(e, rtSet, REQ_SET_CUR, wValue, wIndex, buf, dataLen);
    if (r < 0) {
        int err = errno;
        e->errSetRate = err;
        LOGW("set_sample_rate(%d) SET_CUR falló errno=%d (%s) [UAC%d cs=%d acIface=%d "
             "rt=0x%02x wValue=0x%04x wIndex=0x%04x]%s",
             rate, err, strerror(err), e->isUac2 ? 2 : 1, e->clockSourceId, acIface,
             rtSet, wValue, wIndex,
             (e->isUac2 && err == EPIPE)
                 ? " — EPIPE en UAC2: revisa CLOCK_SELECTOR/Clock Source" : "");
        return -1;
    }
    e->errSetRate = 0;
    /* Verificación best-effort con GET_CUR: lee la frecuencia REAL devuelta. */
    uint8_t rb[4] = {0, 0, 0, 0};
    int gr = ctrl_transfer_in(e, rtGet, REQ_GET_CUR, wValue, wIndex, rb, dataLen);
    if (gr < 0) {
        e->errGetRate = errno;
        e->getRateHz = -1;
    } else {
        e->errGetRate = 0;
        e->getRateHz = (gr >= 4)
            ? (int)((uint32_t)rb[0] | ((uint32_t)rb[1] << 8) | ((uint32_t)rb[2] << 16) | ((uint32_t)rb[3] << 24))
            : (int)(rb[0] | (rb[1] << 8) | (rb[2] << 16));
    }
    atomic_store(&e->clockRateReported, rate);
    LOGI("set_sample_rate(%d) OK (UAC%d cs=%d acIface=%d rt=0x%02x wValue=0x%04x wIndex=0x%04x GET_CUR r=%d hz=%d errnoGet=%d)",
         rate, e->isUac2 ? 2 : 1, e->clockSourceId, acIface, rtSet, wValue, wIndex, gr, e->getRateHz, e->errGetRate);
    return 0;
}

/* Control de un Feature Unit (UAC1/UAC2): wValue = (ControlSelector << 8) |
 * ChannelNumber, wIndex = (EntityID << 8) | interfaz AudioControl. Selectores:
 * Mute=0x01, Volume=0x02. Valor de volumen en 1/256 dB (signed LE).
 * Best-effort: el FreeDSP FU2 declara bmaControls(0)=0x03 (Mute+Volume Master)
 * y Volume en Ch1/Ch2; se prueban Master y canales 1/2 ignorando los que el FU
 * no tenga.
 *
 * CLAVE: el byte bajo de wIndex es el Nº DE INTERFAZ de la AudioControl, NO un
 * 0 hardcodeado. En DACs con la AC en otra interfaz (p.ej. FIIO QX13 o
 * compuestos donde AS-OUT ocupa la 0) el SET_CUR de Mute/Volume iba a la
 * interfaz equivocada: el FU nunca se unmuteaba y, al devolver el DAC a
 * snd-usb-audio, el hardware quedaba EN MUDO (silencio al repetir el ciclo
 * [BP] ON->OFF). Fallback a 0 solo si el parser no encontró AC. */
static int fu_set_ctrl(Engine *e, int selector, int channel, const uint8_t *val, int len) {
    if (e->featureUnitId <= 0) return -1;
    int acIface = e->audioControlIface >= 0 ? e->audioControlIface : 0;
    int wValue = (selector << 8) | (channel & 0xFF);
    int wIndex = ((e->featureUnitId & 0xFF) << 8) | (acIface & 0xFF);
    int r = ctrl_transfer(e, RT_CLASS_IFACE_OUT, REQ_SET_CUR, wValue, wIndex,
                          (uint8_t *)val, len);
    if (r < 0) {
        LOGW("FU(0x%02x) sel=0x%02x ch=%d iface=%d falló r=%d errno=%d (%s)",
             e->featureUnitId, selector, channel, acIface, r, errno, strerror(errno));
    }
    return r;
}

/* Mute/unmute del Feature Unit en Master (Ch0) y Ch1/Ch2, best-effort.
 * Se usa para silenciar el DAC durante cambios de alternate setting / tasa
 * (evita el click audible en la transición y al cerrar el endpoint) sin
 * romper DACs sin Feature Unit: si no hay FU devuelve -1 sin enviar nada. */
static int fu_set_mute(Engine *e, bool mute) {
    if (!e || e->featureUnitId <= 0) return -1;
    uint8_t val = mute ? 1 : 0;
    int ok = 0;
    for (int ch = 0; ch <= 2; ch++) {
        if (fu_set_ctrl(e, FU_MUTE_CONTROL, ch, &val, 1) >= 0) ok++;
    }
    LOGI("fu_set_mute(FU=%d, mute=%d): ok=%d/3", e->featureUnitId,
         mute ? 1 : 0, ok);
    return ok > 0 ? 0 : -1;
}

/* Deja la interfaz AudioStreaming en alternate setting 0 (idle, sin EP iso
 * activo). Best-effort: algunos DAC no implementan alt 0 o ya están en idle. */
/* Devuelve 0 si el SETINTERFACE(alt=0) se aceptó, -1 si falló (best-effort:
 * algunos DAC no implementan alt 0). El resultado se registra en nativeStop
 * para depurar la devolución del DAC a snd-usb-audio. */
static int set_alt_idle(Engine *e) {
    if (!e || e->fd < 0 || e->ifaceNumber < 0) return -1;
    struct usbdevfs_setinterface si;
    si.interface = (unsigned int)e->ifaceNumber;
    si.altsetting = 0;
    if (ioctl(e->fd, USBDEVFS_SETINTERFACE, &si) != 0) {
        LOGW("SETINTERFACE(iface=%d,alt=0 idle) falló errno=%d (%s)",
             e->ifaceNumber, errno, strerror(errno));
        return -1;
    }
    return 0;
}

static int fu_set_volume(Engine *e, int percent) {
    e->lastMuteOk = 0;
    e->lastVolOk = 0;
    if (e->featureUnitId <= 0) return -1;
    /* 1) Volumen en 1/256 dB (0 = 0 dB = bit-perfect). 0% ~ -50 dB aprox.
     *    Se aplica ANTES del unmute: si el DAC estaba muteado no suena un
     *    instante al volumen anterior/máximo antes de atenuar. */
    int db_x256 = (percent >= 100) ? 0 : (-(100 - percent)) * 256 / 2;
    uint8_t buf[2];
    buf[0] = (uint8_t)(db_x256 & 0xFF);
    buf[1] = (uint8_t)((db_x256 >> 8) & 0xFF);
    int volOk = 0;
    for (int ch = 0; ch <= 2; ch++) {
        if (fu_set_ctrl(e, FU_MASTER_VOLUME, ch, buf, 2) >= 0) volOk++;
    }
    /* 2) Asegurar UNMUTE (Mute=0) al final: Master (Ch0) y Ch1/Ch2; se cuentan
     *    los SET_CUR aceptados. */
    uint8_t unmute = 0;
    int muteOk = 0;
    for (int ch = 0; ch <= 2; ch++) {
        if (fu_set_ctrl(e, FU_MUTE_CONTROL, ch, &unmute, 1) >= 0) muteOk++;
    }
    e->lastMuteOk = muteOk;
    e->lastVolOk = volOk;
    LOGI("fu_set_volume(FU=%d, %d%%): volOk=%d muteOk=%d db_x256=%d",
         e->featureUnitId, percent, volOk, muteOk, db_x256);
    /* Ningún control aceptado => el DAC no tiene FU aplicable o está inaccesible:
     * devolver error para que Kotlin no lo dé por aplicado en silencio. */
    return (muteOk > 0 || volOk > 0) ? 0 : -1;
}

/* ---- Hilo isócrono ---- */
static void *iso_thread(void *arg) {
    Engine *e = static_cast<Engine *>(arg);
    /* Prioridad de planificación alta (best-effort: sin root el kernel suele
     * denegarla con EPERM y se ignora el resultado). Reduce la latencia de
     * poll()/REAPURBNDELAY y con ello el jitter entre URBs. */
    (void)setpriority(PRIO_PROCESS, 0, -16);
    const int bytesPerFrame = e->bytesPerFrame > 0 ? e->bytesPerFrame : 1;
    const int framesPerUrb = e->framesPerUrbNominal;
    /* pcm no se rige por el nominal (puede fallar la estimación FS/HS): se
     * dimensiona por la capacidad real del URB (numPackets × maxPacket /
     * bytesPerFrame) para que la cadencia exacta nunca se tope de menos. */
    int maxFramesPerUrb = (ISO_PACKETS_PER_URB * e->maxPacketSize) / bytesPerFrame;
    if (maxFramesPerUrb < framesPerUrb) maxFramesPerUrb = framesPerUrb;
    if (maxFramesPerUrb < 1) maxFramesPerUrb = 1;
    const int pcmFrames = maxFramesPerUrb + 4;
    int32_t *pcm = (int32_t *)malloc((size_t)pcmFrames * e->channels * sizeof(int32_t));
    if (!pcm) {
        e->errUrb = ENOMEM;
        atomic_fetch_add(&e->urbErrors, 1);
        atomic_store(&e->running, 0);
        atomic_store(&e->stopRequested, 1);
        atomic_store(&e->initDone, 1);
        return nullptr;
    }
    toff_acc_init(&e->acc);

    /* Fade de software y mini fade-out al flush: estado local del hilo iso. */
    int32_t *lastFrame = (int32_t *)calloc((size_t)e->channels, sizeof(int32_t));
    double gain = (double)atomic_load(&e->gainCurQ16) / 256.0;
    const double gainStep = 1.0 / ((double)e->sampleRate * 0.008);
    unsigned appliedFlush = atomic_load(&e->flushSeq);
    atomic_store(&e->flushApplied, appliedFlush);
    int flushFadeTotal = 0;
    int flushFadeRemaining = 0;

    /* Empaqueta los frames del tick (en el ring viajan SAMPLES = frames ×
     * channels) al buffer del URB y reparte la carga entre los paquetes iso.
     * `tickFrames` es la cadencia EXACTA por URB según el bus
     * (e->framesPerUrbExact = sampleRate × numPackets × periodo, p. ej. 192
     * frames a 96 kHz HS con interval=1): el DAC isócrono drena a ritmo fijo
     * de bus, así que el tamaño de cada URB debe ser CONSTANTE; medir el
     * reloj de pared sólo trasladaba el jitter del planificador al tamaño de
     * cada URB (audio entrecortado). El acumulador fraccional da la tasa
     * exacta sin drift (44.1 kHz => 44/45 frames alternados). */
    /* Lead-in de silencio inicial: los primeros URBs se envían antes de que
     * el writer entregue PCM (nativeStart aún no ha devuelto el handle). Ese
     * silencio es intencional y NO es un underrun; solo se cuenta una vez que
     * el stream ya entregó muestras reales. */
    int leadIn = 1;
    auto refill = [&](Urb &u, double tickFrames) {
        const int numPackets = (u.numPackets > 0 && u.numPackets <= ISO_PACKETS_PER_URB)
                                   ? u.numPackets : ISO_PACKETS_PER_URB;
        /* El acumulador y el URB razonan en FRAMES; el ring en SAMPLES
         * (frames × channels). Se extraen wantFrames*channels muestras y se
         * recuperan gotFrames = gotSamples / channels para empaquetar/contar. */
        int wantFrames = toff_acc_take(&e->acc, tickFrames);
        if (wantFrames <= 0) wantFrames = 1; /* nunca URB vacío (evita paquetes de 0 bytes) */
        /* Tope por paquete redondeado a frames completos: si maxPacketSize no
         * es múltiplo de bytesPerFrame, buffer_length/bytesPerFrame incluiría
         * frames parciales y el reparto podría mandar > maxPacketSize y cortar
         * un frame (truncar bytes). */
        int maxPacketFrames = e->maxPacketSize / (bytesPerFrame > 0 ? bytesPerFrame : 1);
        int maxFrames = maxPacketFrames * numPackets;
        int bufFrames = u.buffer_length / (bytesPerFrame > 0 ? bytesPerFrame : 1);
        if (maxFrames > bufFrames) maxFrames = bufFrames;
        if (wantFrames > maxFrames) wantFrames = maxFrames;
        if (wantFrames > pcmFrames) wantFrames = pcmFrames;
        int wantSamples = wantFrames * e->channels;
        unsigned fseq = atomic_load(&e->flushSeq);
        if (fseq != appliedFlush) {
            appliedFlush = fseq;
            /* Descarta todo lo encolado antes del seek/flush. Las escrituras
             * nuevas esperan a flushApplied, así que no se pierden. */
            atomic_store_explicit(&e->ringRead,
                                  atomic_load_explicit(&e->ringWrite, memory_order_acquire),
                                  memory_order_release);
            toff_acc_init(&e->acc);
            e->packetAcc = 0.0;
            leadIn = 1;
            flushFadeTotal = (int)((double)e->sampleRate * 0.006);
            if (flushFadeTotal < 1) flushFadeTotal = 1;
            flushFadeRemaining = flushFadeTotal;
            atomic_store_explicit(&e->flushApplied, appliedFlush, memory_order_release);
        }
        int gotSamples;
        int gotRealData = 0;
        int flushingFade = 0;
        if (flushFadeRemaining > 0 && lastFrame) {
            flushingFade = 1;
            /* Mini fade-out (~6 ms) desde el último frame emitido a silencio:
             * evita el click del seek sin reproducir el ring viejo. */
            int ch = e->channels;
            for (int f = 0; f < wantFrames; f++) {
                double k = (flushFadeRemaining > 0)
                    ? (double)flushFadeRemaining / (double)flushFadeTotal : 0.0;
                for (int c = 0; c < ch; c++) {
                    pcm[f * ch + c] = (int32_t)((double)lastFrame[c] * k);
                }
                if (flushFadeRemaining > 0) flushFadeRemaining--;
            }
            gotSamples = wantSamples;
        } else {
            if (flushFadeRemaining > 0) flushFadeRemaining = 0;
            gotSamples = ring_pull(e, pcm, wantSamples);
            int hadData = gotSamples > 0;
            gotRealData = hadData;
            if (gotSamples < wantSamples) {
                if (!leadIn) atomic_fetch_add(&e->underruns, 1);
                memset(pcm, 0, (size_t)wantSamples * sizeof(int32_t));
                gotSamples = wantSamples;
            }
            if (hadData) leadIn = 0;
        }
        int gotFrames = gotSamples / e->channels;
        /* Rampa suave de ganancia (~8 ms full-scale): fade-in al abrir/unmute
         * y fade-out al parar/reconfigurar sin click. Durante el mini fade de
         * flush no se aplica (la rampa reinicia en 0 al terminar). */
        if (!flushingFade) {
            double targetGain = (double)atomic_load(&e->gainTargetQ16) / 256.0;
            if (gain < targetGain && !gotRealData) {
                /* Lead-in/silencio antes del primer PCM real: conserva la
                 * ganancia en 0 para que el fade-in ocurra sobre audio real. */
            } else if (gain != targetGain) {
                for (int i = 0; i < gotSamples; i++) {
                    if (gain < targetGain) {
                        gain += gainStep;
                        if (gain > targetGain) gain = targetGain;
                    } else if (gain > targetGain) {
                        gain -= gainStep;
                        if (gain < targetGain) gain = targetGain;
                    }
                    if (gain != 1.0) pcm[i] = (int32_t)((double)pcm[i] * gain);
                }
                int curQ = (int)(gain * 256.0 + 0.5);
                if (curQ < 0) curQ = 0; else if (curQ > 256) curQ = 256;
                atomic_store(&e->gainCurQ16, curQ);
            } else if (gain == 0.0) {
                memset(pcm, 0, (size_t)gotSamples * sizeof(int32_t));
            } else if (gain != 1.0) {
                for (int i = 0; i < gotSamples; i++) {
                    pcm[i] = (int32_t)((double)pcm[i] * gain);
                }
            }
        } else if (flushFadeRemaining == 0) {
            /* El ring nuevo entra desde silencio con fade-in (~8 ms). */
            gain = 0.0;
            atomic_store(&e->gainCurQ16, 0);
        }
        if (lastFrame && gotFrames > 0) {
            int lastBase = (gotFrames - 1) * e->channels;
            for (int c = 0; c < e->channels; c++) lastFrame[c] = pcm[lastBase + c];
        }
        toff_pack_frames(pcm, gotFrames, e->channels, e->fmt, u.buffer, u.buffer_length);
        /* Reparte gotFrames frames entre numPackets paquetes con cadencia
         * EXACTA por paquete (acumulador fraccional persistente sobre
         * framesPerPacketExact): 44.1 kHz => 44/45 en el mismo patrón siempre,
         * sin depender del total variable de cada URB. La suma se reconcilia
         * con gotFrames para que los lengths cubran EXACTAMENTE los bytes que
         * toff_pack_frames escribió (sin frames huérfanos al final). */
        int fp[ISO_PACKETS_PER_URB];
        int sumFp = 0;
        for (int p = 0; p < numPackets; p++) {
            double v = e->packetAcc + e->framesPerPacketExact;
            int f = (int)v; /* floor (v >= 0) */
            if (f < 0) f = 0;
            if (f > maxPacketFrames) { f = maxPacketFrames; e->packetAcc = 0.0; }
            else e->packetAcc = v - (double)f;
            fp[p] = f;
            sumFp += f;
        }
        int diff = gotFrames - sumFp;
        while (diff > 0) { /* faltan frames: +1 a los primeros con hueco */
            int added = 0;
            for (int p = 0; p < numPackets && diff > 0; p++) {
                if (fp[p] < maxPacketFrames) { fp[p]++; diff--; added = 1; }
            }
            if (!added) break; /* sin hueco (no debería ocurrir: got <= maxFrames) */
        }
        while (diff < 0) { /* sobran: -1 desde los últimos con frames */
            int removed = 0;
            for (int p = numPackets - 1; p >= 0 && diff < 0; p--) {
                if (fp[p] > 0) { fp[p]--; diff++; removed = 1; }
            }
            if (!removed) break;
        }
        for (int p = 0; p < numPackets; p++) {
            int len = fp[p] * bytesPerFrame;
            if (len > e->maxPacketSize) len = e->maxPacketSize;
            u.urb->iso_frame_desc[p].length = (unsigned int)len;
            u.urb->iso_frame_desc[p].actual_length = 0;
            u.urb->iso_frame_desc[p].status = 0;
        }
        u.urb->status = 0;
        u.urb->actual_length = 0;
        if (e->fpuMinSent <= 0 || gotFrames < e->fpuMinSent) e->fpuMinSent = gotFrames;
        if (gotFrames > e->fpuMaxSent) e->fpuMaxSent = gotFrames;
        atomic_fetch_add(&e->framesSent, gotFrames);
    };

    /* Submit inicial: asigna usbdevfs_urb + iso_frame_desc[numPackets] contiguos */
    const int numPackets = ISO_PACKETS_PER_URB;
    int setupOk = 1;
    for (int i = 0; i < e->numUrbs; i++) {
        Urb &u = e->urbs[i];
        u.numPackets = numPackets;
        u.buffer_length = numPackets * e->maxPacketSize;
        size_t urbSize = sizeof(struct usbdevfs_urb) +
                         (size_t)numPackets * sizeof(struct usbdevfs_iso_packet_desc);
        u.urbMem = (uint8_t *)calloc(1, urbSize);
        u.buffer = (uint8_t *)calloc(1, (size_t)u.buffer_length);
        if (!u.urbMem || !u.buffer) { setupOk = 0; break; }
        u.urb = (struct usbdevfs_urb *)u.urbMem;
        u.urb->type = USBDEVFS_URB_TYPE_ISO;
        u.urb->endpoint = (unsigned char)e->epOut;
        u.urb->flags = USBDEVFS_URB_ISO_ASAP;
        u.urb->buffer = u.buffer;
        u.urb->buffer_length = u.buffer_length;
        u.urb->number_of_packets = numPackets;
        for (int p = 0; p < numPackets; p++) {
            u.urb->iso_frame_desc[p].length = e->maxPacketSize;
            u.urb->iso_frame_desc[p].actual_length = 0;
            u.urb->iso_frame_desc[p].status = 0;
        }
        refill(u, e->framesPerUrbExact); /* lead-in exacto: stream constante desde el 1er URB */
        if (ioctl(e->fd, USBDEVFS_SUBMITURB, u.urb) != 0) {
            /* El URB NO queda activo: nativeStart lo comprueba (urbActive==0)
             * y aborta en vez de aparentar reproducción en silencio. */
            atomic_fetch_add(&e->urbErrors, 1);
            e->errUrb = errno;
            u.active = 0;
            LOGE("SUBMITURB inicial errno=%d (%s)", errno, strerror(errno));
        } else {
            u.active = 1;
            atomic_fetch_add(&e->urbActive, 1);
            atomic_fetch_add(&e->submitted, 1);
        }
    }
    if (!setupOk) {
        /* Descarta y reapea aquí para que nativeStart pueda pasar a alt=0 y
         * liberar URBs sin UAF. initDone se marca DESPUÉS de stopRequested=1
         * para que nativeStart aborte siempre (incluso si quedara algún URB). */
        drain_discarded_urbs(e);
        atomic_store(&e->running, 0);
        atomic_store(&e->stopRequested, 1);
        atomic_store(&e->initDone, 1);
        free(lastFrame);
        free(pcm);
        return nullptr;
    }
    atomic_store(&e->initDone, 1); /* nativeStart ya puede evaluar el estado */

    struct pollfd pfd;
    pfd.fd = e->fd;
    pfd.events = POLLIN;

    while (atomic_load(&e->running) && !atomic_load(&e->stopRequested)) {
        int pr = poll(&pfd, 1, 20);
        if (pr < 0) {
            if (errno == EINTR) continue;
            /* Error fatal en poll: el motor MUERE. Sin esto running seguía a 1
             * y nativeWrite aceptaba datos hacia un ring que ya nadie drenaba
             * (silencio hasta llenar el ring y timeout). */
            atomic_fetch_add(&e->urbErrors, 1);
            e->errUrb = errno;
            LOGW("iso_thread: poll errno=%d (%s) — detiene motor", errno, strerror(errno));
            atomic_store(&e->stopRequested, 1);
            atomic_store(&e->running, 0);
            break;
        }
        /* Pasada 1: recolecta los URBs completados en este ciclo (non-blocking).
         * El kernel devuelve el puntero del URB completado. */
        Urb *done[MAX_URBS];
        int nDone = 0;
        for (int guard = 0; guard < MAX_URBS; guard++) {
            struct usbdevfs_urb *reaped = nullptr;
            int rr = ioctl(e->fd, USBDEVFS_REAPURBNDELAY, &reaped);
            if (rr != 0 || !reaped) break;
            atomic_fetch_add(&e->reaped, 1);
            atomic_fetch_sub(&e->urbActive, 1); /* ya no está en vuelo */
            if (reaped->status != 0) {
                atomic_fetch_add(&e->urbErrors, 1);
                e->errUrb = reaped->status;
            }
            /* Identifica el URB del pool por su buffer y limpia active antes
             * de comprobar stopRequested para no descartar un URB ya reapeado. */
            Urb *match = nullptr;
            for (int i = 0; i < e->numUrbs; i++) {
                if (e->urbs[i].active && e->urbs[i].buffer == reaped->buffer) {
                    match = &e->urbs[i];
                    break;
                }
            }
            if (match) match->active = 0;
            if (atomic_load(&e->stopRequested)) break;
            if (match && nDone < MAX_URBS) done[nDone++] = match;
        }
        if (nDone == 0) {
            /* Sin URBs en vuelo (todos muertos por fallo de re-submit) no hay
             * nada que esperar: salir y marcar el motor parado. */
            if (atomic_load(&e->urbActive) <= 0) {
                atomic_store(&e->stopRequested, 1);
                atomic_store(&e->running, 0);
                break;
            }
            continue;
        }
        /* Pasada 2: cadencia CONSTANTE por URB (framesPerUrbExact). El DAC
         * isócrono drena a ritmo fijo de bus (125 µs/paquete en HS,
         * bInterval=1); calcular el tick con el reloj de pared sólo inyectaba
         * el jitter del planificador en el tamaño de cada URB (audio
         * entrecortado). toff_acc_take mantiene la tasa exacta sin drift para
         * tasas no enteras (44.1/88.2 kHz) con su acumulador fraccional. */
        for (int k = 0; k < nDone; k++) {
            if (atomic_load(&e->stopRequested)) break;
            Urb &u = *done[k];
            refill(u, e->framesPerUrbExact);
            if (ioctl(e->fd, USBDEVFS_SUBMITURB, u.urb) != 0) {
                atomic_fetch_add(&e->urbErrors, 1);
                e->errUrb = errno;
                u.active = 0;
            } else {
                u.active = 1;
                atomic_fetch_add(&e->urbActive, 1);
                atomic_fetch_add(&e->submitted, 1);
            }
        }
    }

    /* Stop/error: discard + reap de URBs pendientes para que SETINTERFACE(alt=0)
     * no choque con URBs en vuelo y free_urbs() no libere buffers que el kernel
     * aún use (close(dup_fd) no mata URBs mientras UsbDeviceConnection siga vivo). */
    drain_discarded_urbs(e);
    atomic_store(&e->running, 0);
    atomic_store(&e->stopRequested, 1);
    free(lastFrame);
    free(pcm);
    LOGI("iso_thread sale: underruns=%ld framesSent=%ld urbErrors=%ld",
         (long)atomic_load(&e->underruns), (long)atomic_load(&e->framesSent),
         (long)atomic_load(&e->urbErrors));
    return nullptr;
}

} /* namespace */

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeStart(
    JNIEnv *env, jobject thiz, jint fd, jbyteArray descBlob,
    jint sampleRate, jint channels, jint bitDepthSrc) {
    (void)thiz;
    if (fd < 0 || sampleRate <= 0 || channels <= 0) {
        set_start_error("parámetros inválidos fd=%d rate=%d ch=%d bit=%d",
                        fd, sampleRate, channels, bitDepthSrc);
        return (jlong)-1;
    }

    Engine *e = (Engine *)calloc(1, sizeof(Engine));
    if (!e) {
        set_start_error("sin memoria (calloc Engine)");
        return (jlong)-12;
    }
    e->fd = dup(fd);
    if (e->fd < 0) {
        int err = errno;
        set_start_error("dup(fd=%d) falló errno=%d (%s)", fd, err, strerror(err));
        free(e);
        return (jlong)-err;
    }
    e->sampleRate = sampleRate;
    e->channels = channels;
    e->bitDepthSrc = bitDepthSrc;
    e->ifaceNumber = -1;

    jsize blen = env->GetArrayLength(descBlob);
    jbyte *b = env->GetByteArrayElements(descBlob, NULL);
    ToffUsbAudioInfo info;
    memset(&info, 0, sizeof(info));
    if (b) toff_parse_uac((const uint8_t *)b, (int)blen, &info);
    if (b) env->ReleaseByteArrayElements(descBlob, b, JNI_ABORT);

    if (!info.valid) {
        LOGE("nativeStart: sin interfaz AudioStreaming válida");
        set_start_error("descriptor de config inválido (%d bytes): sin interfaz "
                        "AudioStreaming OUT UAC1/UAC2 válida", (int)blen);
        close(e->fd); free(e);
        return (jlong)-2;
    }
    e->isUac2 = info.isUac2;
    e->clockSourceId = info.clockSourceId;
    e->featureUnitId = info.featureUnitId;
    e->audioControlIface = info.audioControlIface;

    ToffUsbAltSetting alt;
    memset(&alt, 0, sizeof(alt));
    int altIdx = toff_pick_alt(&info, sampleRate, channels, bitDepthSrc, &alt);
    if (altIdx < 0 || alt.epOutMaxPacket <= 0) {
        LOGE("nativeStart: sin alternate setting para %dHz/%dch/%dbit",
             sampleRate, channels, bitDepthSrc);
        set_start_error("sin alternate setting para %dHz/%dch/%dbit "
                        "(UAC%d alts=%d asOutIface=%d clock=%d fpu=%d)",
                        sampleRate, channels, bitDepthSrc, info.isUac2 ? 2 : 1,
                        info.altCount, info.asOutIface, info.clockSourceId,
                        info.featureUnitId);
        close(e->fd); free(e);
        return (jlong)-3;
    }
    /* SETINTERFACE usa el número de interfaz DEL ALT ELEGIDO (bInterfaceNumber
     * del descriptor), no info.streamingIface: en DACs compuestos con varias
     * interfaces AudioStreaming (OUT + mic IN) pueden no coincidir. */
    e->ifaceNumber = alt.ifaceNumber;
    e->altSetting = alt.altSetting;
    /* Canales: el parser respeta bNrChannels (UAC1 FORMAT_TYPE d4; 2 por
     * defecto). Si el DAC declara otros, avisar (el empaquetado usa los de
     * la pista; un mismatch indica un formato mal casado). */
    if (alt.channels > 0 && alt.channels != channels) {
        LOGW("nativeStart: DAC declara %d ch (alt %d) pero la pista trae %d ch",
             alt.channels, alt.altSetting, channels);
    }
    e->epOut = alt.epOutAddress;
    e->epInFeedback = alt.epInFeedbackAddress;
    e->maxPacketSize = alt.epOutMaxPacket;
    /* bmAttributes: bits0-1 tipo transferencia (01=iso), bits2-3 sync:
     * 01=async (0x05: el DAC marca el ritmo y expone EP IN de feedback,
     * fb>0). El envío OUT es igual de válido en async/sync/adapt: se paces
     * por framesPerUrbExact y no se depende de leer el feedback para escribir. */
    e->isAsync = ((alt.epOutAttr >> 2) & 0x03) == 0x01;

    /* Formato on-wire (bytes/muestra) lo dicta bSubslotSize (UAC2) o, en su
     * defecto, bBitResolution/8 (UAC1). NO usar bitResolution para esto: en UAC2
     * el descriptor FORMAT_TYPE_I trae subslot en d4 y bits en d5, y el ancho
     * físico por muestra es el subslot (2->S16_LE, 3->S24_3LE, 4->S32_LE). */
    int capBytes = alt.subframeSize > 0 ? alt.subframeSize : (alt.bitResolution + 7) / 8;
    if (capBytes < 1) capBytes = 2;
    e->subslot = alt.subframeSize;
    e->fmt = capBytes >= 4 ? TOFF_FMT_S32_LE : (capBytes == 3 ? TOFF_FMT_S24_3LE : TOFF_FMT_S16_LE);
    e->sampleBytes = capBytes;
    e->bytesPerFrame = e->channels * capBytes;

    int bInterval = alt.epOutInterval > 0 ? alt.epOutInterval : 1;
    e->bInterval = bInterval;
    /* Heurística FS/HS: un EP isócrono FS tiene wMaxPacketSize <= 1023; en HS
     * puede llegar hasta 3072 (3 transacciones/microframe). En FS el periodo
     * base es 1 ms (bInterval en ms); en HS es 125 µs por microframe. */
    e->isHighSpeed = (e->isUac2 || e->maxPacketSize > 1023);
    if (e->isHighSpeed) {
        /* HS: 2^(bInterval - 1) microframes de 125 µs. */
        int shift = (bInterval > 0 && bInterval <= 16) ? (bInterval - 1) : 0;
        e->microframeUs = 125 * (1 << shift);
    } else {
        /* FS: bInterval en ms (1 => 1000 µs). */
        e->microframeUs = 1000 * bInterval;
    }
    int microPerUrb = ISO_PACKETS_PER_URB;
    e->framesPerUrbNominal = (int)((double)sampleRate * (microPerUrb * e->microframeUs) / 1e6);
    if (e->framesPerUrbNominal <= 0) e->framesPerUrbNominal = 1;
    e->framesPerUrbExact = (double)sampleRate * (microPerUrb * e->microframeUs) / 1e6;
    e->framesPerPacketExact = e->framesPerUrbExact / (double)ISO_PACKETS_PER_URB;

    /* El ring guarda MUESTRAS int32 (frames × canales interleaved): capacidad
     * ~0.5 s de samples (>= ringFrames * channels), potencia de 2. */
    uint32_t ringSamples = (uint32_t)((double)sampleRate * 0.5 * (double)e->channels);
    if (ringSamples < 8192) ringSamples = 8192;
    e->ringCap = ring_capacity(ringSamples);
    e->ringBuf = (int32_t *)calloc(e->ringCap, sizeof(int32_t));
    if (!e->ringBuf) {
        set_start_error("sin memoria para ring buffer (%u muestras)", e->ringCap);
        close(e->fd); free(e);
        return (jlong)-12;
    }
    atomic_init(&e->ringRead, 0);
    atomic_init(&e->ringWrite, 0);
    /* Arranca en ganancia 0: nativeSetVolume() la sube a 1 tras aplicar el
     * volumen y hacer unmute al FU (fade-in ~8 ms sin click). */
    atomic_init(&e->gainTargetQ16, 0);
    atomic_init(&e->gainCurQ16, 0);
    atomic_init(&e->flushSeq, 0);
    atomic_init(&e->flushApplied, 0);
    atomic_init(&e->minSeekGen, 0);
    atomic_init(&e->running, 1);
    atomic_init(&e->stopRequested, 0);
    atomic_init(&e->initDone, 0);
    atomic_init(&e->urbActive, 0);
    atomic_init(&e->underruns, 0);
    atomic_init(&e->framesSent, 0);
    atomic_init(&e->urbErrors, 0);
    atomic_init(&e->submitted, 0);
    atomic_init(&e->reaped, 0);
    atomic_init(&e->lastErrno, 0);
    atomic_init(&e->clockRateReported, 0);
    e->numUrbs = MAX_URBS;

    /* Silencia el Feature Unit ANTES de tocar alternate setting y tasa: evita
     * el click en la transición de reloj/subslot del DAC. Luego pasa por
     * alt 0 (idle), aplica el alt destino, fija la tasa y deja un breve margen
     * de estabilización antes de lanzar los URBs. El unmute lo hace
     * UsbDirectBackend.open con fu_set_volume() una vez nativeStart retorna. */
    fu_set_mute(e, true);
    set_alt_idle(e);
    usleep(3000);

    /* Selecciona el alternate setting (desacopla snd-usb-audio / activa EP iso).
     * ifaceNumber = alt.ifaceNumber (bInterfaceNumber del descriptor del alt
     * elegido), NO info.streamingIface: en DACs compuestos pueden diferir. */
    struct usbdevfs_setinterface si;
    si.interface = (unsigned int)e->ifaceNumber;
    si.altsetting = (unsigned int)e->altSetting;
    if (ioctl(e->fd, USBDEVFS_SETINTERFACE, &si) != 0) {
        e->errSetIf = errno;
        LOGW("SETINTERFACE(iface=%d,alt=%d) falló errno=%d (%s)", e->ifaceNumber,
             e->altSetting, errno, strerror(errno));
        /* continua: algunos kernels ya dejan el alt activo al hacer claim */
    } else {
        e->errSetIf = 0;
    }

    /* Fija la frecuencia (best-effort) */
    set_sample_rate(e, sampleRate);

    /* Estabilización del reloj/altsetting (20-30 ms) antes de enviar audio. */
    usleep(25000);

    int prc = pthread_create(&e->isoThread, NULL, iso_thread, e);
    if (prc != 0) {
        LOGE("nativeStart: pthread_create falló error=%d (%s)", prc, strerror(prc));
        set_start_error("pthread_create falló error=%d (%s)", prc, strerror(prc));
        set_alt_idle(e);
        usleep(3000);
        fu_set_mute(e, false);
        free(e->ringBuf); close(e->fd); free(e);
        return (jlong)-13;
    }
    /* Espera al submit inicial de URBs (20 ioctls, ~ms). Si NINGÚN URB quedó
     * activo (SUBMITURB falló en todos: EP inválido, interfaz no reclamada,
     * kernel sin soporte iso...), NO se aparenta reproducción: se aborta y
     * nativeStart devuelve error para que el caller caiga a otro backend. */
    for (int i = 0; i < 500 && !atomic_load(&e->initDone); i++) usleep(1000);
    int urbActive = atomic_load(&e->urbActive);
    if (urbActive <= 0 || atomic_load(&e->stopRequested)) {
        LOGE("nativeStart: 0/%d URBs activos transmitiendo (urbErrors=%ld errUrb=%d) — aborta",
             e->numUrbs, (long)atomic_load(&e->urbErrors), e->errUrb);
        set_start_error(
            "0/%d URBs isocronos activos (urbErrors=%ld errUrb=%d errSetIf=%d "
            "errSetRate=%d errGetRate=%d) iface=%d alt=%d ep=0x%02x mp=%d "
            "EP reclamado? revisa claimAudioInterfaces",
            e->numUrbs, (long)atomic_load(&e->urbErrors), e->errUrb,
            e->errSetIf, e->errSetRate, e->errGetRate, e->ifaceNumber,
            e->altSetting, e->epOut, e->maxPacketSize);
        atomic_store(&e->stopRequested, 1);
        atomic_store(&e->running, 0);
        pthread_join(e->isoThread, NULL);
        set_alt_idle(e);
        usleep(3000);
        fu_set_mute(e, false);
        close(e->fd);
        e->fd = -1;
        if (atomic_load(&e->urbActive) == 0) {
            free_urbs(e);
        } else {
            LOGW("nativeStart abort: %d URB(s) sin reapear; se omite free_urbs",
                 atomic_load(&e->urbActive));
        }
        free(e->ringBuf);
        free(e);
        return (jlong)-14;
    }
    LOGI("nativeStart OK: UAC%d alt=%d ep=0x%02x iface=%d %dHz/%dch src=%dbit dac=%dbit(subslot=%d) ring=%u uSB=%d/%d fpu=%d cs=%d",
         e->isUac2 ? 2 : 1, e->altSetting, e->epOut, e->ifaceNumber, sampleRate, channels, bitDepthSrc,
         e->sampleBytes * 8, e->subslot, e->ringCap, urbActive, e->numUrbs,
         e->featureUnitId, e->clockSourceId);
    return (jlong)(intptr_t)e;
}

JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeWrite(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray pcm, jint offset, jint length,
    jlong seekGen) {
    (void)thiz;
    Engine *e = (Engine *)(intptr_t)handle;
    /* Válido también para dispositivos async (attr=0x05, fb=1): el hilo iso
     * drena el ring con la cadencia nominal independientemente del feedback. */
    if (!e || !atomic_load(&e->running)) return -1;
    if (offset < 0 || length <= 0 || (length & 3) != 0) return -1;
    /* Un chunk de una posición anterior al último seek se descarta antes de
     * tocar el ring (evita colar audio viejo si el flush ya terminó). */
    if (seekGen >= 0 && (long)seekGen < atomic_load(&e->minSeekGen)) return -3;
    /* Captura la generación de flush al entrar: si llega un flush nuevo
     * mientras esperábamos, este write es viejo y debe abortar (-3) en vez
     * de publicar sus muestras con la generación nueva. */
    unsigned gen = atomic_load_explicit(&e->flushSeq, memory_order_acquire);
    int waited = 0;
    while (atomic_load_explicit(&e->flushApplied, memory_order_acquire) != gen) {
        if (atomic_load_explicit(&e->flushSeq, memory_order_acquire) != gen) return -3;
        if (!atomic_load(&e->running)) return -1;
        if (++waited > 250) return -1;
        usleep(1000);
    }
    if (seekGen >= 0 && (long)seekGen < atomic_load(&e->minSeekGen)) return -3;
    int samples = length / 4; /* int32 LE */
    jbyte *src = env->GetByteArrayElements(pcm, NULL);
    if (!src) return -1;
    int32_t *tmp = (int32_t *)malloc((size_t)samples * sizeof(int32_t));
    if (!tmp) { env->ReleaseByteArrayElements(pcm, src, JNI_ABORT); return -12; }
    memcpy(tmp, src + offset, (size_t)samples * sizeof(int32_t));
    env->ReleaseByteArrayElements(pcm, src, JNI_ABORT);
    if (!atomic_load(&e->running)) { free(tmp); return -1; }
    if (seekGen >= 0 && (long)seekGen < atomic_load(&e->minSeekGen)) {
        free(tmp);
        return -3;
    }
    int pushed = ring_push(e, tmp, samples, gen);
    free(tmp);
    if (pushed < 0) return pushed; /* -3 = abortado por flush */
    return pushed * 4;
}

JNIEXPORT jlong JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeGetUnderruns(JNIEnv *env, jobject, jlong handle) {
    (void)env; Engine *e = (Engine *)(intptr_t)handle;
    return e ? (jlong)atomic_load(&e->underruns) : 0;
}
JNIEXPORT jlong JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeGetFramesSent(JNIEnv *env, jobject, jlong handle) {
    (void)env; Engine *e = (Engine *)(intptr_t)handle;
    return e ? (jlong)atomic_load(&e->framesSent) : 0;
}
JNIEXPORT jlong JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeGetUrbErrors(JNIEnv *env, jobject, jlong handle) {
    (void)env; Engine *e = (Engine *)(intptr_t)handle;
    return e ? (jlong)atomic_load(&e->urbErrors) : 0;
}
JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeGetClockRate(JNIEnv *env, jobject, jlong handle) {
    (void)env; Engine *e = (Engine *)(intptr_t)handle;
    return e ? (jint)atomic_load(&e->clockRateReported) : 0;
}
JNIEXPORT jstring JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeGetDetail(JNIEnv *env, jobject, jlong handle) {
    Engine *e = (Engine *)(intptr_t)handle;
    if (!e) return env->NewStringUTF("sin motor");
    const char *fmtName = (e->fmt == TOFF_FMT_S16_LE) ? "S16_LE"
                        : (e->fmt == TOFF_FMT_S24_3LE) ? "S24_3LE" : "S32_LE";
    uint32_t ringFill = (atomic_load(&e->ringWrite) - atomic_load(&e->ringRead)) & (e->ringCap - 1);
    char buf[1024];
    snprintf(buf, sizeof(buf),
             "UAC%d %s @ %dHz %dbit/%dch subslot=%d mp=%d bi=%d %s %s alt=%d EP=0x%02x fb=%d "
             "asIface=%d acIface=%d cs=%d fpu=%d muteOk=%d volOk=%d | errSetIf=%d errSetRate=%d "
             "errGetRate=%d getRate=%dHz errUrb=%d | frames=%ld underruns=%ld urbErr=%ld "
             "fpuMin=%d fpuMax=%d urbSubmitted=%d/%d sub=%ld reap=%ld ringFill=%u run=%d",
             e->isUac2 ? 2 : 1, fmtName, e->sampleRate, e->sampleBytes * 8, e->channels,
             e->subslot, e->maxPacketSize, e->bInterval,
             e->isHighSpeed ? "HS" : "FS", e->isAsync ? "async" : "sync/adapt",
             e->altSetting, e->epOut, e->epInFeedback,
             e->ifaceNumber, e->audioControlIface, e->clockSourceId, e->featureUnitId,
             e->lastMuteOk, e->lastVolOk,
             e->errSetIf, e->errSetRate, e->errGetRate, e->getRateHz, e->errUrb,
             (long)atomic_load(&e->framesSent), (long)atomic_load(&e->underruns),
             (long)atomic_load(&e->urbErrors),
             e->fpuMinSent, e->fpuMaxSent,
             atomic_load(&e->urbActive), e->numUrbs,
             (long)atomic_load(&e->submitted),
             (long)atomic_load(&e->reaped), ringFill, atomic_load(&e->running));
    return env->NewStringUTF(buf);
}
JNIEXPORT jstring JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeGetLastStartError(JNIEnv *env, jobject) {
    char buf[sizeof(g_lastStartError)];
    pthread_mutex_lock(&g_startErrMutex);
    memcpy(buf, g_lastStartError, sizeof(buf));
    pthread_mutex_unlock(&g_startErrMutex);
    buf[sizeof(buf) - 1] = '\0';
    return env->NewStringUTF(buf);
}
JNIEXPORT jboolean JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeSetVolume(JNIEnv *env, jobject, jlong handle, jfloat percent) {
    (void)env; Engine *e = (Engine *)(intptr_t)handle;
    if (!e) return JNI_FALSE;
    /* Redondea (no trunca): 73/100f*100f puede dar 72.99999 -> 72%. */
    float pct = percent * 100.0f;
    if (!(pct >= 0.0f)) pct = 0.0f; /* también atrapa NaN */
    if (pct > 100.0f) pct = 100.0f;
    int p = (int)(pct + 0.5f);
    int ok = fu_set_volume(e, p) == 0;
    /* Tras el volumen/unmute, sube la ganancia de software de 0 a 1 (~8 ms):
     * el primer audio tras abrir/reconfigurar entra con fade-in, sin click. */
    if (atomic_load(&e->running)) atomic_store(&e->gainTargetQ16, 256);
    return ok ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeFlush(
    JNIEnv *env, jobject, jlong handle, jlong seekGen) {
    (void)env;
    Engine *e = (Engine *)(intptr_t)handle;
    if (!e) return;
    if (seekGen >= 0) {
        long sg = (long)seekGen;
        long cur = atomic_load(&e->minSeekGen);
        if (sg > cur) atomic_store(&e->minSeekGen, sg);
    }
    /* Marca flush atómico: el hilo iso descarta el ring y aplica un mini
     * fade-out (~6 ms); ring_push/nativeWrite en vuelo lo detectan y abortan
     * en <=1 ms en vez de esperar hasta 300 ms. */
    atomic_fetch_add(&e->flushSeq, 1);
}

JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeGetAltSetting(JNIEnv *env, jobject, jlong handle) {
    (void)env;
    Engine *e = (Engine *)(intptr_t)handle;
    return e ? (jint)e->altSetting : -1;
}

JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativePickAlt(
    JNIEnv *env, jobject, jbyteArray descBlob, jint sampleRate, jint channels, jint bitDepthSrc) {
    if (!descBlob || sampleRate <= 0 || channels <= 0) return -1;
    jsize blen = env->GetArrayLength(descBlob);
    jbyte *b = env->GetByteArrayElements(descBlob, NULL);
    if (!b) return -1;
    ToffUsbAudioInfo info;
    memset(&info, 0, sizeof(info));
    toff_parse_uac((const uint8_t *)b, (int)blen, &info);
    env->ReleaseByteArrayElements(descBlob, b, JNI_ABORT);
    if (!info.valid) return -1;
    ToffUsbAltSetting alt;
    memset(&alt, 0, sizeof(alt));
    int altIdx = toff_pick_alt(&info, sampleRate, channels, bitDepthSrc, &alt);
    if (altIdx < 0 || alt.epOutMaxPacket <= 0) return -1;
    return (jint)alt.altSetting;
}

JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeAttachKernelDriver(
    JNIEnv *env, jobject, jint fd, jint ifaceNumber) {
    (void)env;
    if (fd < 0 || ifaceNumber < 0) return -EINVAL;
    struct usbdevfs_ioctl cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.ifno = (int)ifaceNumber;
    cmd.ioctl_code = (int)USBDEVFS_CONNECT;
    cmd.data = nullptr;
    /* OJO: el kernel (proc_ioctl->device_attach) devuelve 1 cuando ENLAZÓ un
     * driver y 0 cuando no hubo ninguno coincidente; ioctl(2) propaga ese
     * valor. Tratar "r != 0" como error clasificaba el éxito (r=1) en la rama
     * de fallo con un errno viejo. Contrato: 1 = acoplada (o ya lo estaba),
     * 0 = sin driver coincidente, <0 = -errno. */
    int r = ioctl(fd, USBDEVFS_IOCTL, &cmd);
    if (r > 0) {
        LOGI("USBDEVFS_CONNECT(iface=%d): driver del kernel re-acoplado OK",
             (int)ifaceNumber);
        return 1;
    }
    if (r < 0) {
        int err = errno;
        /* EBUSY es normal si al re-acoplar AudioControl, snd-usb-audio ya
         * reclamó también las interfaces AudioStreaming asociadas. */
        if (err == EBUSY) {
            LOGI("USBDEVFS_CONNECT(iface=%d): ya reclamada por driver del kernel",
                 (int)ifaceNumber);
            return 1;
        }
        LOGW("USBDEVFS_CONNECT(iface=%d) falló errno=%d (%s)",
             (int)ifaceNumber, err, strerror(err));
        return -err;
    }
    LOGI("USBDEVFS_CONNECT(iface=%d): sin driver coincidente (device_attach=0)",
         (int)ifaceNumber);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeStop(JNIEnv *env, jobject, jlong handle) {
    (void)env;
    Engine *e = (Engine *)(intptr_t)handle;
    if (!e) return;
    /* 1) Fade-out de software (~8 ms) y mute del FU antes de parar el stream:
     *    evita el click audible. */
    atomic_store(&e->gainTargetQ16, 0);
    for (int i = 0; i < 16 && atomic_load(&e->gainCurQ16) > 0; i++) {
        usleep(1000);
    }
    fu_set_mute(e, true);
    /* 2) Detener y esperar a iso_thread (descarta y reapea todos los URBs)
     *    ANTES de SETINTERFACE(alt=0): hacerlo con URBs en vuelo daba EBUSY
     *    y dejaba la interfaz streaming fuera de idle. */
    atomic_store(&e->stopRequested, 1);
    atomic_store(&e->running, 0);
    pthread_join(e->isoThread, NULL);
    /* 3) Dejar la interfaz en alt=0 (idle) y quitar el Mute del FU para que
     *    snd-usb-audio / AudioFlinger no hereden el DAC silenciado al recuperar
     *    el control del dispositivo. El mute del paso 1 es hardware y persiste
     *    tras el re-bind: el unmute se reintenta (espera ~20 ms tras alt 0 +
     *    hasta 3 intentos con backoff de 15 ms) porque un solo intento podía
     *    perderse en DACs lentos y dejar el DAC EN MUDO (silencio al repetir
     *    el ciclo [BP] ON->OFF). DACs sin FU: sin reintentos (benigno). */
    const int altIdle = set_alt_idle(e);
    int unmuteOk = -1;
    if (e->featureUnitId > 0) {
        usleep(20000);
        for (int attempt = 0; attempt < 3; attempt++) {
            unmuteOk = fu_set_mute(e, false);
            if (unmuteOk == 0) break;
            if (attempt < 2) usleep(15000);
        }
        if (unmuteOk != 0) {
            LOGE("nativeStop: UNMUTE del FU(0x%02x) falló tras 3 intentos — "
                 "el DAC puede quedar EN MUDO al re-acoplar snd-usb-audio",
                 e->featureUnitId);
        }
    }
    LOGI("nativeStop: URBsPendientes=%d altIdle=%d fpu=0x%02x unmute=%d%s",
         atomic_load(&e->urbActive), altIdle, e->featureUnitId, unmuteOk,
         e->featureUnitId <= 0 ? " (sin FU: benigno)"
         : (unmuteOk == 0 ? " (FU unmuteado para snd-usb-audio)" : ""));
    if (e->fd >= 0) { close(e->fd); e->fd = -1; }
    /* 4) Solo liberar URBs si iso_thread reapeó todos: e->fd es un dup() y
     *    close(e->fd) NO mata URBs mientras UsbDeviceConnection siga abierto. */
    if (atomic_load(&e->urbActive) == 0) {
        free_urbs(e);
    } else {
        LOGW("nativeStop: %d URB(s) sin reapear; se omite free_urbs para evitar UAF",
             atomic_load(&e->urbActive));
    }
    free(e->ringBuf);
    free(e);
}

} /* extern "C" */
