/*
 * JNI del decodificador FLAC bit-exacto (dr_flac) para TOFF USB Direct.
 *
 * Define DR_FLAC_IMPLEMENTATION en este único traducción (dr_flac.h es
 * single-header, dominio público / MIT-0). Expone vía JNI:
 *  - apertura desde un file descriptor (content:// / SAF) con callbacks
 *    read/seek/tell sobre el fd (dup propio; nunca cierra el fd de Kotlin),
 *  - lectura de STREAMINFO (sampleRate, channels, bitsPerSample, totalFrames),
 *  - decode en bloques a int32_t con drflac_read_pcm_frames_s32 (preserva los
 *    24/32 bits exactos, left-aligned a 32 bits, SIN truncar a 16-bit),
 *  - seek (drflac_seek_to_pcm_frame) y cierre seguro (drflac_free + close dup).
 *
 * Clase JNI: com.amlouwu7.toff.engine.FlacNativeDecoder
 */
#include <jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>

#define DR_FLAC_IMPLEMENTATION
#include "third_party/dr_flac.h"

#define TAG "TidalFlac"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

namespace {

/* Estado de un decoder FLAC abierto desde un fd. */
struct FlacHandle {
    drflac *flac;
    int fdOrig;   /* fd pasado desde Kotlin (NO se cierra aquí) */
    int fdDup;    /* dup propio que cierra nativeClose */
    int sampleRate;
    int channels;
    int bitDepth;
    uint64_t totalFrames;
};

/* --- callbacks de dr_flac sobre el fd --- */
size_t onRead(void *pUserData, void *pBufferOut, size_t bytesToRead) {
    int fd = *static_cast<int *>(pUserData);
    size_t total = 0;
    uint8_t *p = static_cast<uint8_t *>(pBufferOut);
    while (total < bytesToRead) {
        ssize_t r = read(fd, p + total, bytesToRead - total);
        if (r < 0) {
            if (errno == EINTR) continue;
            return total; /* error: devuelve lo leído (0 si nada) */
        }
        if (r == 0) break; /* EOF */
        total += (size_t)r;
    }
    return total;
}

drflac_bool32 onSeek(void *pUserData, int offset, drflac_seek_origin origin) {
    int fd = *static_cast<int *>(pUserData);
    int whence = DRFLAC_SEEK_SET;
    switch (origin) {
        case DRFLAC_SEEK_SET: whence = SEEK_SET; break;
        case DRFLAC_SEEK_CUR: whence = SEEK_CUR; break;
        case DRFLAC_SEEK_END: whence = SEEK_END; break;
        default: return DRFLAC_FALSE;
    }
    off_t res = lseek(fd, (off_t)offset, whence);
    return res == (off_t)-1 ? DRFLAC_FALSE : DRFLAC_TRUE;
}

drflac_bool32 onTell(void *pUserData, drflac_int64 *pCursor) {
    int fd = *static_cast<int *>(pUserData);
    off_t res = lseek(fd, 0, SEEK_CUR);
    if (res == (off_t)-1) return DRFLAC_FALSE;
    *pCursor = (drflac_int64)res;
    return DRFLAC_TRUE;
}

} /* namespace */

extern "C" {

/* Abre el FLAC desde un fd (dup propio). Devuelve puntero-opaco como jlong,
 * o valor negativo = errno/código de error. */
JNIEXPORT jlong JNICALL
Java_com_amlouwu7_toff_engine_FlacNativeDecoder_nativeOpenFd(
    JNIEnv *env, jobject thiz, jint fd) {
    (void)env; (void)thiz;
    if (fd < 0) return (jlong)-1;
    int dupFd = dup(fd);
    if (dupFd < 0) {
        LOGE("nativeOpenFd: dup(fd) falló errno=%d", errno);
        return (jlong)-errno;
    }
    FlacHandle *h = static_cast<FlacHandle *>(calloc(1, sizeof(FlacHandle)));
    if (!h) { close(dupFd); return (jlong)-12; /* ENOMEM */ }
    h->fdOrig = fd;
    h->fdDup = dupFd;

    h->flac = drflac_open(onRead, onSeek, onTell, &h->fdDup, NULL);
    if (!h->flac) {
        LOGE("nativeOpenFd: drflac_open falló (¿FLAC válido?)");
        free(h);
        close(dupFd);
        return (jlong)-2; /* error de parseo */
    }
    h->sampleRate = (int)h->flac->sampleRate;
    h->channels = (int)h->flac->channels;
    h->bitDepth = (int)h->flac->bitsPerSample;
    h->totalFrames = (uint64_t)h->flac->totalPCMFrameCount;
    LOGI("nativeOpenFd OK: %d Hz, %d ch, %d-bit, totalFrames=%llu",
         h->sampleRate, h->channels, h->bitDepth,
         (unsigned long long)h->totalFrames);
    return (jlong)(intptr_t)h;
}

JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_engine_FlacNativeDecoder_nativeGetSampleRate(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    FlacHandle *h = reinterpret_cast<FlacHandle *>(intptr_t(handle));
    return h ? (jint)h->sampleRate : 0;
}

JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_engine_FlacNativeDecoder_nativeGetChannels(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    FlacHandle *h = reinterpret_cast<FlacHandle *>(intptr_t(handle));
    return h ? (jint)h->channels : 0;
}

JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_engine_FlacNativeDecoder_nativeGetBitDepth(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    FlacHandle *h = reinterpret_cast<FlacHandle *>(intptr_t(handle));
    return h ? (jint)h->bitDepth : 0;
}

JNIEXPORT jlong JNICALL
Java_com_amlouwu7_toff_engine_FlacNativeDecoder_nativeGetTotalFrames(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    FlacHandle *h = reinterpret_cast<FlacHandle *>(intptr_t(handle));
    return h ? (jlong)h->totalFrames : 0;
}

/* Decodifica hasta frameCount frames a int32 (left-aligned) en `out`
 * (IntArray interleaved: frameCount*channels). Devuelve frames leídos,
 * 0 = EOF, negativo = error. */
JNIEXPORT jint JNICALL
Java_com_amlouwu7_toff_engine_FlacNativeDecoder_nativeReadS32(
    JNIEnv *env, jobject thiz, jlong handle, jint frameCount, jintArray out) {
    (void)env; (void)thiz;
    FlacHandle *h = reinterpret_cast<FlacHandle *>(intptr_t(handle));
    if (!h || !h->flac || frameCount <= 0 || !out) return -1;

    jsize cap = env->GetArrayLength(out);
    jlong wantFrames = (jlong)frameCount;
    jlong maxFramesByCap = (jlong)cap / (jlong)h->channels;
    if (wantFrames > maxFramesByCap) wantFrames = maxFramesByCap;
    if (wantFrames <= 0) return -1;

    /* Buffer temporal int32 (dr_flac escribe interleaved s32). */
    size_t samples = (size_t)wantFrames * (size_t)h->channels;
    int32_t *tmp = static_cast<int32_t *>(malloc(samples * sizeof(int32_t)));
    if (!tmp) return -12;

    drflac_uint64 read = drflac_read_pcm_frames_s32(h->flac, (drflac_uint64)wantFrames, tmp);
    if (read == 0) { free(tmp); return 0; } /* EOF */

    /* Copia a IntArray (jint = 32-bit). */
    jintArray local = out;
    jint *dst = env->GetIntArrayElements(local, NULL);
    if (!dst) { free(tmp); return -1; }
    jsize copy = (jsize)(read * (drflac_uint64)h->channels);
    if (copy > cap) copy = cap;
    memcpy(dst, tmp, (size_t)copy * sizeof(jint));
    env->ReleaseIntArrayElements(local, dst, 0);
    free(tmp);
    return (jint)read;
}

JNIEXPORT jboolean JNICALL
Java_com_amlouwu7_toff_engine_FlacNativeDecoder_nativeSeekToFrame(
    JNIEnv *env, jobject thiz, jlong handle, jlong frame) {
    (void)env; (void)thiz;
    FlacHandle *h = reinterpret_cast<FlacHandle *>(intptr_t(handle));
    if (!h || !h->flac) return JNI_FALSE;
    drflac_bool32 ok = drflac_seek_to_pcm_frame(h->flac, (drflac_uint64)frame);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_amlouwu7_toff_engine_FlacNativeDecoder_nativeClose(
    JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    FlacHandle *h = reinterpret_cast<FlacHandle *>(intptr_t(handle));
    if (!h) return;
    if (h->flac) { drflac_free(h->flac, NULL); h->flac = NULL; }
    if (h->fdDup >= 0) { close(h->fdDup); h->fdDup = -1; } /* cierra el dup, NO el fd de Kotlin */
    free(h);
}

} /* extern "C" */
