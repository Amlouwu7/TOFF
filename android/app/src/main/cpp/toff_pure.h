#ifndef TOFF_PURE_H
#define TOFF_PURE_H

#include <stdint.h>
#include <string.h>

/*
 * Lógica PURA de TOFF USB Direct (sin JNI, sin usbdevfs, sin Android) para
 * poder testearla en host:
 *  - Empaquetado PCM int32 (left-aligned 32-bit, convención dr_flac) a
 *    S16_LE / S24_3LE / S32_LE según el alternate setting activo del DAC.
 *  - Acumulador fraccional exacto de frames (44.1/88.2/96/192 kHz...) sin drift.
 *  - Parseo de descriptores UAC1/UAC2 desde el blob de configuración cruda.
 *
 * Convención dr_flac: drflac_read_pcm_frames_s32 deja la muestra ALINEADA A
 * IZQUIERDA en 32 bits (16-bit -> v<<16, 24-bit -> v<<8). Por eso el empaquetado
 * toma los bits ALTOS según el ancho del DAC.
 */

#ifdef __cplusplus
extern "C" {
#endif

/* ---- Formatos PCM del DAC ---- */
typedef enum {
    TOFF_FMT_S16_LE = 2, /* 16-bit little-endian (2 bytes/muestra)   */
    TOFF_FMT_S24_3LE = 3, /* 24-bit little-endian packed (3 bytes)     */
    TOFF_FMT_S32_LE = 4  /* 32-bit little-endian (4 bytes/muestra)    */
} ToffPcmFormat;

/* Empaqueta UNA muestra int32 (left-aligned) al formato de destino. */
static inline void toff_pack_sample(int32_t s, ToffPcmFormat fmt, uint8_t *out) {
    switch (fmt) {
        case TOFF_FMT_S16_LE: {
            int16_t v = (int16_t)(s >> 16); /* bits altos 16 */
            out[0] = (uint8_t)(v & 0xFF);
            out[1] = (uint8_t)((v >> 8) & 0xFF);
            break;
        }
        case TOFF_FMT_S24_3LE: {
            int32_t v = s >> 8; /* bits altos 24 */
            out[0] = (uint8_t)(v & 0xFF);
            out[1] = (uint8_t)((v >> 8) & 0xFF);
            out[2] = (uint8_t)((v >> 16) & 0xFF);
            break;
        }
        case TOFF_FMT_S32_LE:
        default: {
            uint32_t u = (uint32_t)s;
            out[0] = (uint8_t)(u & 0xFF);
            out[1] = (uint8_t)((u >> 8) & 0xFF);
            out[2] = (uint8_t)((u >> 16) & 0xFF);
            out[3] = (uint8_t)((u >> 24) & 0xFF);
            break;
        }
    }
}

/* Empaqueta frames int32 interleaved (canal-interleavados) al formato destino.
 * Devuelve los bytes escritos, o -1 si dstCap es insuficiente. */
static inline int toff_pack_frames(const int32_t *src, int frameCount, int channels,
                                   ToffPcmFormat fmt, uint8_t *dst, int dstCap) {
    const int sampleBytes = (fmt == TOFF_FMT_S16_LE) ? 2 : (fmt == TOFF_FMT_S24_3LE) ? 3 : 4;
    const int totalBytes = frameCount * channels * sampleBytes;
    if (totalBytes > dstCap) return -1;
    int o = 0;
    const int n = frameCount * channels;
    for (int i = 0; i < n; i++) {
        toff_pack_sample(src[i], fmt, dst + o);
        o += sampleBytes;
    }
    return totalBytes;
}

/* ---- Acumulador fraccional exacto de frames ----
 * Para tasas no enteras por microframe (44.1 kHz => 44.1 frames/ms), acumula la
 * fracción y emite la parte entera, de modo que el promedio a largo plazo sea
 * exacto sin drift. */
typedef struct {
    double acc; /* frames fraccionarios acumulados */
} ToffFrameAccumulator;

static inline void toff_acc_init(ToffFrameAccumulator *a) { a->acc = 0.0; }

/* Añade `framesPerTickExact` (p.ej. sampleRate/tickHz) y devuelve la parte
 * entera de frames a emitir este tick (la fracción se conserva). */
static inline int toff_acc_take(ToffFrameAccumulator *a, double framesPerTickExact) {
    a->acc += framesPerTickExact;
    int n = (int)a->acc;
    if (n < 0) n = 0;
    a->acc -= (double)n;
    return n;
}

/* ---- Parseo de descriptores UAC1/UAC2 ---- */

/* Un alternate setting de audio streaming OUT con su FORMAT_TYPE. */
typedef struct {
    int ifaceNumber;         /* bInterfaceNumber de la interfaz dueña del alt
                              * (se usa tal cual en USBDEVFS_SETINTERFACE) */
    int altSetting;          /* bAlternateSetting (>0 para streaming) */
    int formatType;          /* 1=PCM */
    int channels;            /* bNrChannels (UAC1 FORMAT_TYPE d4; 2 si no hay) */
    int subframeSize;        /* bSubframeSize (UAC1) / bSubslotSize (UAC2) */
    int bitResolution;       /* bBitResolution (16/24/32)             */
    int samFreqType;         /* UAC1: 0=continuo (discreteRates[0..1]=rango),
                              * n>0 = n frecuencias discretas; UAC2: 0     */
    int discreteRates[8];    /* frecuencias discretas (UAC1), 0 si no hay */
    int discreteRateCount;
    int epOutAddress;        /* dirección del endpoint isócrono OUT   */
    int epOutAttr;           /* bmAttributes del EP OUT (sync/adaptive/async) */
    int epOutMaxPacket;      /* wMaxPacketSize EP OUT                 */
    int epOutInterval;       /* bInterval EP OUT (microframes 2^(bInterval-1) en HS) */
    int epInFeedbackAddress; /* dirección del EP isócrono IN de feedback (async), 0 si no */
} ToffUsbAltSetting;

typedef struct {
    int valid;
    int isUac2;              /* protocol 0x20 (UAC2) vs 0x00 (UAC1) */
    int audioControlIface;   /* nº de interfaz AudioControl, -1 si no */
    int clockSourceId;       /* bClockID del Clock Source de la ruta OUT, 0 si no */
    int featureUnitId;       /* bUnitID del Feature Unit de la ruta OUT, 0 si no */
    int featureHasVolume;    /* el Feature Unit OUT expone control de volumen */
    int featureHasMute;
    int featureMuteChannel;  /* canal del FU OUT que tiene Mute (-1 si desconocido) */
    int streamingIface;      /* nº de interfaz AudioStreaming OUT, -1 si no (= asOutIface) */
    int asOutIface;          /* interfaz AudioStreaming con EP isócrono OUT, -1 si no */
    int asTerminalLink;      /* bTerminalLink del AS OUT (IT de entrada de la ruta) */
    int streamingSubclass;   /* 0x02 (AudioStreaming) */
    ToffUsbAltSetting alts[8];
    int altCount;
    int bestAltForRate;      /* índice en alts[] del mejor para la tasa pedida, -1 */
} ToffUsbAudioInfo;

/* Recorre el blob de descriptores de configuración y rellena `info`.
 * `data`/`len` = blob crudo completo (config + interfaces + class + EP). */
void toff_parse_uac(const uint8_t *data, int len, ToffUsbAudioInfo *info);

/* Selecciona el mejor alternate setting para (sampleRate, channels, bitDepth):
 * prefiere un contenedor de >=24 bits compatible con la tasa para PCM 16/24
 * (16-bit empaquetado left-aligned en 24/32 es bit-perfect y evita cambiar de
 * altSetting entre pistas 16/24), sin truncar bits y con la tasa exacta (o la
 * discreta más cercana). Devuelve el índice en info->alts[] o -1.
 * Rellena *outAlt con el elegido. */
int toff_pick_alt(const ToffUsbAudioInfo *info, int sampleRate, int channels,
                  int bitDepth, ToffUsbAltSetting *outAlt);

#ifdef __cplusplus
} /* extern "C" */
#endif

#endif /* TOFF_PURE_H */
