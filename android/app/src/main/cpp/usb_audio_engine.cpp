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
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <time.h>
#include <sys/ioctl.h>
#include "third_party/toff_usbdevfs.h"

#include "toff_pure.h"

#define TAG "UsbAudioEngine"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

#define MAX_URBS 20
#define ISO_PACKETS_PER_URB 16

/* UAC control: request type/class-specific + selectors */
#define RT_CLASS_IFACE_OUT 0x21 /* host->device, class, interface */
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

    /* Ring buffer SPSC de frames int32 interleaved (cap potencia de 2) */
    int32_t *ringBuf;
    uint32_t ringCap;
    atomic_uint ringRead;  /* consume hilo iso */
    atomic_uint ringWrite; /* produce nativeWrite */

    Urb urbs[MAX_URBS];
    int numUrbs;
    pthread_t isoThread;
    atomic_int running;
    atomic_int stopRequested;

    atomic_long underruns;
    atomic_long framesSent;
    atomic_long urbErrors;
    atomic_int clockRateReported;
    atomic_int lastErrno;

    ToffFrameAccumulator acc;
    double framesPerUrbExact;
    int framesPerUrbNominal;
};

/* ---- Ring buffer SPSC lock-free ---- */
static uint32_t ring_capacity(uint32_t frames) {
    uint32_t cap = 1024;
    while (cap < frames) cap <<= 1;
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
static int ring_push(Engine *e, const int32_t *src, int frames) {
    if ((uint32_t)frames > ring_free(e)) {
        int waited = 0;
        while (ring_free(e) == 0 && waited < 300 && atomic_load(&e->running)) {
            usleep(1000);
            waited++;
        }
        if ((uint32_t)frames > ring_free(e)) frames = (int)ring_free(e);
        if (frames <= 0) return 0;
    }
    uint32_t w = atomic_load_explicit(&e->ringWrite, memory_order_relaxed);
    for (int i = 0; i < frames; i++) {
        e->ringBuf[(w + (uint32_t)i) & (e->ringCap - 1)] = src[i];
    }
    atomic_store_explicit(&e->ringWrite, (w + (uint32_t)frames) & (e->ringCap - 1),
                          memory_order_release);
    return frames;
}
static int ring_pull(Engine *e, int32_t *dst, int frames) {
    uint32_t used = ring_used(e);
    if ((uint32_t)frames > used) frames = (int)used;
    if (frames <= 0) return 0;
    uint32_t r = atomic_load_explicit(&e->ringRead, memory_order_relaxed);
    for (int i = 0; i < frames; i++) {
        dst[i] = e->ringBuf[(r + (uint32_t)i) & (e->ringCap - 1)];
    }
    atomic_store_explicit(&e->ringRead, (r + (uint32_t)frames) & (e->ringCap - 1),
                          memory_order_release);
    return frames;
}

/* ---- Control transfer (SET_CUR frecuencia / volumen) ---- */
static int ctrl_transfer(Engine *e, int bRequest, int wValue, int wIndex,
                         uint8_t *data, int len) {
    struct usbdevfs_ctrltransfer ct;
    memset(&ct, 0, sizeof(ct));
    ct.bRequestType = RT_CLASS_IFACE_OUT;
    ct.bRequest = (uint8_t)bRequest;
    ct.wValue = (uint16_t)wValue;
    ct.wIndex = (uint16_t)wIndex;
    ct.wLength = (uint16_t)len;
    ct.timeout = 1000;
    ct.data = data;
    int r = ioctl(e->fd, USBDEVFS_CONTROL, &ct);
    if (r < 0) atomic_store(&e->lastErrno, errno);
    return r;
}

/* Control transfer de LECTURA (device->host): GET_CUR / GET_RANGE. */
static int ctrl_transfer_in(Engine *e, int bRequest, int wValue, int wIndex,
                            uint8_t *data, int len) {
    struct usbdevfs_ctrltransfer ct;
    memset(&ct, 0, sizeof(ct));
    ct.bRequestType = 0xA1; /* device->host, class, interface */
    ct.bRequest = (uint8_t)bRequest;
    ct.wValue = (uint16_t)wValue;
    ct.wIndex = (uint16_t)wIndex;
    ct.wLength = (uint16_t)len;
    ct.timeout = 1000;
    ct.data = data;
    int r = ioctl(e->fd, USBDEVFS_CONTROL, &ct);
    if (r < 0) atomic_store(&e->lastErrno, errno);
    return r;
}

static int set_sample_rate(Engine *e, int rate) {
    uint8_t buf[4];
    int wValue, dataLen;
    if (e->isUac2) {
        /* UAC2: Clock Source, 4 bytes LE */
        buf[0] = (uint8_t)(rate & 0xFF);
        buf[1] = (uint8_t)((rate >> 8) & 0xFF);
        buf[2] = (uint8_t)((rate >> 16) & 0xFF);
        buf[3] = (uint8_t)((rate >> 24) & 0xFF);
        wValue = (CT_AUDIO << 8) | 0; /* CN=0; clockSourceId va en wIndex */
        dataLen = 4;
    } else {
        /* UAC1: endpoint OUT, 3 bytes LE */
        buf[0] = (uint8_t)(rate & 0xFF);
        buf[1] = (uint8_t)((rate >> 8) & 0xFF);
        buf[2] = (uint8_t)((rate >> 16) & 0xFF);
        wValue = (CT_AUDIO << 8) | (e->epOut & 0xFF);
        dataLen = 3;
    }
    /* wIndex: UAC2 -> interfaz AudioControl (el Clock Source vive ahí);
     * UAC1 -> interfaz AudioStreaming (el control apunta al endpoint OUT). */
    int iface = e->audioControlIface >= 0 ? e->audioControlIface : e->ifaceNumber;
    int wIndex = e->isUac2
        ? (((e->clockSourceId & 0xFF) << 8) | (iface & 0xFF))
        : e->ifaceNumber;
    int r = ctrl_transfer(e, REQ_SET_CUR, wValue, wIndex, buf, dataLen);
    if (r < 0) {
        LOGW("set_sample_rate(%d) SET_CUR falló errno=%d (%s) [wIndex=%d]",
             rate, errno, strerror(errno), wIndex);
        return -1;
    }
    /* Verificación best-effort con GET_CUR (algunos DACs no lo soportan). */
    uint8_t rb[4] = {0, 0, 0, 0};
    int gr = ctrl_transfer_in(e, REQ_GET_CUR, wValue, wIndex, rb, dataLen);
    atomic_store(&e->clockRateReported, rate);
    LOGI("set_sample_rate(%d) OK (UAC%d ep=0x%02x cs=%d wIndex=%d GET_CUR=%d/%d)",
         rate, e->isUac2 ? 2 : 1, e->epOut, e->clockSourceId, wIndex, gr,
         gr >= (int)dataLen ? (int)(rb[0] | (rb[1] << 8) | (rb[2] << 16)) : -1);
    return 0;
}

static int fu_set_volume(Engine *e, int percent) {
    if (e->featureUnitId <= 0) return -1;
    /* best-effort: Master Volume del Feature Unit en 1/256 dB. El rango real
     * (min/max/res) debería leerse con GET_RANGE; aquí se mapea de forma
     * aproximada (0% ~ -50 dB, 100% = 0 dB) y se ajusta en dispositivo. */
    if (percent >= 100) {
        /* 0 dB = sin atenuación (bit-perfect). */
        uint8_t buf[2] = {0, 0};
        int wValue = (FU_MASTER_VOLUME << 8) | 0;
        int fuIface = e->audioControlIface >= 0 ? e->audioControlIface : e->ifaceNumber;
        int wIndex = ((e->featureUnitId & 0xFF) << 8) | (fuIface & 0xFF);
        return ctrl_transfer(e, REQ_SET_CUR, wValue, wIndex, buf, 2);
    }
    int db_x256 = (-(100 - percent)) * 256 / 2; /* 0% -> -12800 (-50 dB) */
    uint8_t buf[2];
    buf[0] = (uint8_t)(db_x256 & 0xFF);
    buf[1] = (uint8_t)((db_x256 >> 8) & 0xFF);
    int wValue = (FU_MASTER_VOLUME << 8) | 0;
    int fuIface = e->audioControlIface >= 0 ? e->audioControlIface : e->ifaceNumber;
    int wIndex = ((e->featureUnitId & 0xFF) << 8) | (fuIface & 0xFF);
    return ctrl_transfer(e, REQ_SET_CUR, wValue, wIndex, buf, 2);
}

/* Reloj monotónico en segundos (double) para pacing por tiempo real. */
static double nowSec(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec / 1e9;
}

/* ---- Hilo isócrono ---- */
static void *iso_thread(void *arg) {
    Engine *e = static_cast<Engine *>(arg);
    const int bytesPerFrame = e->bytesPerFrame;
    const int framesPerUrb = e->framesPerUrbNominal;
    const int pcmFrames = framesPerUrb + 4;
    int32_t *pcm = (int32_t *)malloc((size_t)pcmFrames * e->channels * sizeof(int32_t));
    if (!pcm) {
        atomic_store(&e->running, 0);
        return nullptr;
    }
    toff_acc_init(&e->acc);

    /* Empaqueta `want` frames desde el ring al buffer del URB y reparte la
     * carga entre los paquetes iso. `tickFrames` es cuántos frames "tocan"
     * este tick: en el submit inicial = framesPerUrb (lead-in); en el bucle =
     * sampleRate × (segundos reales desde el refill anterior), lo que hace el
     * pacing INDEPENDIENTE de FS/HS (se mide el periodo real del bus). El
     * acumulador fraccional da la tasa exacta sin drift (44.1 kHz => 44/45
     * frames alternados). */
    auto refill = [&](Urb &u, double tickFrames) {
        const int numPackets = u.numPackets > 0 ? u.numPackets : ISO_PACKETS_PER_URB;
        int want = toff_acc_take(&e->acc, tickFrames);
        if (want <= 0) want = 1; /* nunca URB vacío (evita paquetes de 0 bytes) */
        int maxFrames = u.buffer_length / (bytesPerFrame > 0 ? bytesPerFrame : 1);
        if (want > maxFrames) want = maxFrames;
        if (want > pcmFrames) want = pcmFrames;
        int got = ring_pull(e, pcm, want);
        if (got < want) {
            atomic_fetch_add(&e->underruns, 1);
            memset(pcm, 0, (size_t)want * e->channels * sizeof(int32_t));
            got = want;
        }
        toff_pack_frames(pcm, got, e->channels, e->fmt, u.buffer, u.buffer_length);
        /* Reparte `got` frames entre numPackets paquetes (resto a los primeros). */
        int perPacket = got / numPackets;
        int rem = got - perPacket * numPackets;
        for (int p = 0; p < numPackets; p++) {
            int fp = perPacket + (p < rem ? 1 : 0);
            int len = fp * bytesPerFrame;
            if (len > e->maxPacketSize) len = e->maxPacketSize;
            u.urb->iso_frame_desc[p].length = (unsigned int)len;
            u.urb->iso_frame_desc[p].actual_length = 0;
            u.urb->iso_frame_desc[p].status = 0;
        }
        u.urb->status = 0;
        u.urb->actual_length = 0;
        atomic_fetch_add(&e->framesSent, got);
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
        refill(u, (double)framesPerUrb); /* lead-in nominal */
        if (ioctl(e->fd, USBDEVFS_SUBMITURB, u.urb) != 0) {
            atomic_fetch_add(&e->urbErrors, 1);
            atomic_store(&e->lastErrno, errno);
            LOGE("SUBMITURB inicial errno=%d (%s)", errno, strerror(errno));
        }
        u.active = 1;
    }
    if (!setupOk) {
        for (int i = 0; i < e->numUrbs; i++) {
            free(e->urbs[i].urbMem); e->urbs[i].urbMem = nullptr; e->urbs[i].urb = nullptr;
            free(e->urbs[i].buffer); e->urbs[i].buffer = nullptr;
        }
        free(pcm);
        atomic_store(&e->running, 0);
        return nullptr;
    }

    struct pollfd pfd;
    pfd.fd = e->fd;
    pfd.events = POLLIN;
    double tLast = nowSec();

    while (atomic_load(&e->running) && !atomic_load(&e->stopRequested)) {
        int pr = poll(&pfd, 1, 20);
        if (pr < 0) {
            if (errno == EINTR) continue;
            atomic_fetch_add(&e->urbErrors, 1);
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
            if (reaped->status != 0) {
                atomic_fetch_add(&e->urbErrors, 1);
                atomic_store(&e->lastErrno, reaped->status);
            }
            if (atomic_load(&e->stopRequested)) break;
            /* Identifica el URB del pool por su buffer. */
            Urb *match = nullptr;
            for (int i = 0; i < e->numUrbs; i++) {
                if (e->urbs[i].active && e->urbs[i].buffer == reaped->buffer) {
                    match = &e->urbs[i];
                    break;
                }
            }
            if (match && nDone < MAX_URBS) done[nDone++] = match;
        }
        if (nDone == 0) continue;
        /* Pasada 2: reparte el tiempo REAL transcurrido entre los URBs
         * completados. El tick = sampleRate × dt / nDone da la tasa exacta
         * midiendo el periodo real del bus (independiente de FS/HS). */
        double now = nowSec();
        double dt = now - tLast;
        tLast = now;
        if (dt <= 0.0) dt = 0.0005;
        if (dt > 0.5) dt = 0.5; /* acota tras una parada (no acumular burst) */
        double tick = (double)e->sampleRate * dt / (double)nDone;
        for (int k = 0; k < nDone; k++) {
            Urb &u = *done[k];
            refill(u, tick);
            if (ioctl(e->fd, USBDEVFS_SUBMITURB, u.urb) != 0) {
                atomic_fetch_add(&e->urbErrors, 1);
                u.active = 0;
            }
        }
    }

    /* Stop: discard de URBs pendientes (nunca bloquear indefinidamente) */
    for (int i = 0; i < e->numUrbs; i++) {
        Urb &u = e->urbs[i];
        if (u.active && u.urb) {
            ioctl(e->fd, USBDEVFS_DISCARDURB, u.urb);
            u.active = 0;
        }
        free(u.urbMem);
        u.urbMem = nullptr;
        u.urb = nullptr;
        free(u.buffer);
        u.buffer = nullptr;
    }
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
    if (fd < 0 || sampleRate <= 0 || channels <= 0) return (jlong)-1;

    Engine *e = (Engine *)calloc(1, sizeof(Engine));
    if (!e) return (jlong)-12;
    e->fd = dup(fd);
    if (e->fd < 0) { free(e); return (jlong)-errno; }
    e->sampleRate = sampleRate;
    e->channels = channels;
    e->bitDepthSrc = bitDepthSrc;
    e->ifaceNumber = -1;

    jsize blen = env->GetArrayLength(descBlob);
    jbyte *b = env->GetByteArrayElements(descBlob, NULL);
    ToffUsbAudioInfo info;
    toff_parse_uac((const uint8_t *)b, (int)blen, &info);
    env->ReleaseByteArrayElements(descBlob, b, JNI_ABORT);

    if (!info.valid) {
        LOGE("nativeStart: sin interfaz AudioStreaming válida");
        close(e->fd); free(e);
        return (jlong)-2;
    }
    e->isUac2 = info.isUac2;
    e->clockSourceId = info.clockSourceId;
    e->featureUnitId = info.featureUnitId;
    e->ifaceNumber = info.streamingIface;
    e->audioControlIface = info.audioControlIface;

    ToffUsbAltSetting alt;
    int altIdx = toff_pick_alt(&info, sampleRate, channels, bitDepthSrc, &alt);
    if (altIdx < 0 || alt.epOutMaxPacket <= 0) {
        LOGE("nativeStart: sin alternate setting para %dHz/%dch/%dbit",
             sampleRate, channels, bitDepthSrc);
        close(e->fd); free(e);
        return (jlong)-3;
    }
    e->altSetting = alt.altSetting;
    e->epOut = alt.epOutAddress;
    e->epInFeedback = alt.epInFeedbackAddress;
    e->maxPacketSize = alt.epOutMaxPacket;
    /* bmAttributes: bits0-1 tipo transferencia (01=iso), bit2 = sync (0=async). */
    e->isAsync = ((alt.epOutAttr >> 2) & 0x03) == 0x01;

    int capBits = alt.bitResolution > 0 ? alt.bitResolution : 16;
    e->fmt = capBits >= 32 ? TOFF_FMT_S32_LE : (capBits >= 24 ? TOFF_FMT_S24_3LE : TOFF_FMT_S16_LE);
    e->sampleBytes = (e->fmt == TOFF_FMT_S16_LE) ? 2 : (e->fmt == TOFF_FMT_S24_3LE) ? 3 : 4;
    e->bytesPerFrame = e->channels * e->sampleBytes;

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

    uint32_t ringFrames = (uint32_t)((double)sampleRate * 0.5);
    if (ringFrames < 4096) ringFrames = 4096;
    e->ringCap = ring_capacity(ringFrames);
    e->ringBuf = (int32_t *)calloc(e->ringCap, sizeof(int32_t));
    if (!e->ringBuf) { close(e->fd); free(e); return (jlong)-12; }
    atomic_init(&e->ringRead, 0);
    atomic_init(&e->ringWrite, 0);
    atomic_init(&e->running, 1);
    atomic_init(&e->stopRequested, 0);
    atomic_init(&e->underruns, 0);
    atomic_init(&e->framesSent, 0);
    atomic_init(&e->urbErrors, 0);
    atomic_init(&e->lastErrno, 0);
    atomic_init(&e->clockRateReported, 0);
    e->numUrbs = MAX_URBS;

    /* Selecciona el alternate setting (desacopla snd-usb-audio / activa EP iso) */
    struct usbdevfs_setinterface si;
    si.interface = (unsigned int)e->ifaceNumber;
    si.altsetting = (unsigned int)e->altSetting;
    if (ioctl(e->fd, USBDEVFS_SETINTERFACE, &si) != 0) {
        LOGW("SETINTERFACE(iface=%d,alt=%d) falló errno=%d (%s)", e->ifaceNumber,
             e->altSetting, errno, strerror(errno));
        atomic_store(&e->lastErrno, errno);
        /* continua: algunos kernels ya dejan el alt activo al hacer claim */
    }

    /* Fija la frecuencia (best-effort) */
    set_sample_rate(e, sampleRate);

    if (pthread_create(&e->isoThread, NULL, iso_thread, e) != 0) {
        LOGE("nativeStart: pthread_create falló");
        free(e->ringBuf); close(e->fd); free(e);
        return (jlong)-13;
    }
    LOGI("nativeStart OK: UAC%d alt=%d ep=0x%02x %dHz/%dch src=%dbit dac=%dbit ring=%u fpu=%d",
         e->isUac2 ? 2 : 1, e->altSetting, e->epOut, sampleRate, channels, bitDepthSrc,
         capBits, e->ringCap, e->framesPerUrbNominal);
    return (jlong)(intptr_t)e;
}

JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeWrite(
    JNIEnv *env, jobject thiz, jlong handle, jbyteArray pcm, jint offset, jint length) {
    (void)thiz;
    Engine *e = (Engine *)(intptr_t)handle;
    if (!e || !atomic_load(&e->running)) return -1;
    int samples = length / 4; /* int32 LE */
    if (samples <= 0) return 0;
    jbyte *src = env->GetByteArrayElements(pcm, NULL);
    if (!src) return -1;
    int32_t *tmp = (int32_t *)malloc((size_t)samples * sizeof(int32_t));
    if (!tmp) { env->ReleaseByteArrayElements(pcm, src, JNI_ABORT); return -12; }
    memcpy(tmp, src + offset, (size_t)samples * sizeof(int32_t));
    env->ReleaseByteArrayElements(pcm, src, JNI_ABORT);
    int pushed = ring_push(e, tmp, samples);
    free(tmp);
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
    char buf[384];
    snprintf(buf, sizeof(buf),
             "UAC%d • %s @ %dHz • alt=%d EP=0x%02x fb=%d %s %dbit/%dch mp=%d bi=%d %s fpu=%d acIface=%d errno=%d",
             e->isUac2 ? 2 : 1, fmtName, e->sampleRate,
             e->altSetting, e->epOut, e->epInFeedback,
             e->isAsync ? "async" : "sync/adapt",
             e->sampleBytes * 8, e->channels,
             e->maxPacketSize, e->bInterval,
             e->isHighSpeed ? "HS" : "FS",
             e->featureUnitId, e->audioControlIface, atomic_load(&e->lastErrno));
    return env->NewStringUTF(buf);
}
JNIEXPORT jboolean JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeSetVolume(JNIEnv *env, jobject, jlong handle, jfloat percent) {
    (void)env; Engine *e = (Engine *)(intptr_t)handle;
    if (!e) return JNI_FALSE;
    int p = (int)(percent * 100.0f);
    if (p < 0) p = 0;
    if (p > 100) p = 100;
    return fu_set_volume(e, p) == 0 ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL
Java_com_amlouwu7_toff_audio_UsbDirectBackend_nativeStop(JNIEnv *env, jobject, jlong handle) {
    (void)env;
    Engine *e = (Engine *)(intptr_t)handle;
    if (!e) return;
    atomic_store(&e->stopRequested, 1);
    atomic_store(&e->running, 0);
    pthread_join(e->isoThread, NULL); /* join total antes de cerrar el fd */
    if (e->fd >= 0) { close(e->fd); e->fd = -1; }
    free(e->ringBuf);
    free(e);
}

} /* extern "C" */
