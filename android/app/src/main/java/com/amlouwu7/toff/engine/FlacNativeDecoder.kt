package com.amlouwu7.toff.engine

import android.content.Context
import android.media.AudioFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.amlouwu7.toff.audio.PcmFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decodificador FLAC BIT-EXACTO vía dr_flac (NDK), para la ruta USB Direct
 * (bit-perfect). A diferencia de [FlacDecoder] (MediaCodec, que trunca 24-bit a
 * 16-bit en muchos HAL), este decodificador usa dr_flac en C++ y entrega cada
 * muestra como int32 LEFT-ALIGNED a 32 bits (16-bit -> v<<16, 24-bit -> v<<8),
 * preservando los 24/32 bits reales del archivo sin truncar.
 *
 * Flujo: [prepare] abre un fd sobre el content URI (contentResolver) y se lo
 * pasa a native (nativeOpenFd hace dup interno; el fd de Kotlin se cierra en
 * [release]). [decodeNext] lee bloques con drflac_read_pcm_frames_s32 y los
 * vuelca a [dst] como PCM 32-bit little-endian interleaved. [sourceFormat]
 * expone el bitDepth REAL del STREAMINFO (para que UsbDirectBackend elija el
 * alternate setting correcto y no degrade a 16-bit).
 *
 * Si la librería nativa no está disponible (p. ej. build sin NDK), [prepare]
 * devuelve false y el motor cae al [FlacDecoder] de MediaCodec.
 */
class FlacNativeDecoder : AudioDecoder {

    // --- JNI (com.amlouwu7.toff.engine.FlacNativeDecoder) ---
    private external fun nativeOpenFd(fd: Int): Long
    private external fun nativeGetSampleRate(handle: Long): Int
    private external fun nativeGetChannels(handle: Long): Int
    private external fun nativeGetBitDepth(handle: Long): Int
    private external fun nativeGetTotalFrames(handle: Long): Long
    private external fun nativeReadS32(handle: Long, frameCount: Int, out: IntArray): Int
    private external fun nativeSeekToFrame(handle: Long, frame: Long): Boolean
    private external fun nativeClose(handle: Long)

    companion object {
        private const val DECODE_FRAMES = 4096

        /** ¿Está cargada la librería nativa? (false -> fallback MediaCodec). */
        @Volatile
        var nativeAvailable: Boolean = false
            private set

        init {
            nativeAvailable = try {
                System.loadLibrary("toff_usb_audio")
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    private var handle: Long = 0L
    private var pfd: ParcelFileDescriptor? = null
    private var frameBuf: IntArray? = null

    private var sampleRate = 0
    private var channels = 0
    private var bitDepth = 0

    /** Último motivo de fallo de [prepare]/[awaitFormat] (para «Info USB»). */
    @Volatile
    var lastError: String? = null
        private set

    /** PCM de salida: int32 left-aligned (lo que consume UsbDirectBackend). */
    override val format: PcmFormat?
        get() = if (handle != 0L && sampleRate > 0 && channels > 0) {
            PcmFormat(sampleRate, channels, AudioFormat.ENCODING_PCM_32BIT)
        } else {
            null
        }

    /** Formato REAL del archivo (STREAMINFO): bitDepth verdadero (24/32...). */
    override val sourceFormat: PcmFormat?
        get() = if (sampleRate > 0 && channels > 0 && bitDepth > 0) {
            PcmFormat(sampleRate, channels, encForBits(bitDepth))
        } else {
            null
        }

    override fun prepare(context: Context, uri: Uri): Boolean {
        if (!nativeAvailable) {
            lastError = "libtoff_usb_audio no disponible"
            return false
        }
        release()
        lastError = null
        return try {
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            if (descriptor == null) {
                lastError = "openFileDescriptor devolvió null"
                return false
            }
            pfd = descriptor
            // getFd() devuelve el int fd subyacente (el FileDescriptor de Java no
            // lo expone). nativeOpenFd hace dup interno; el pfd se cierra en
            // [release] (native usa su propio dup para read/seek).
            val h = nativeOpenFd(descriptor.fd)
            if (h <= 0L) {
                lastError = if (h == -2L) {
                    "no es un FLAC válido (dr_flac err=-2)"
                } else {
                    "nativeOpenFd err=$h"
                }
                closePfd()
                return false
            }
            handle = h
            sampleRate = nativeGetSampleRate(h)
            channels = nativeGetChannels(h)
            bitDepth = nativeGetBitDepth(h)
            if (sampleRate <= 0 || channels <= 0 || bitDepth <= 0) {
                lastError = "STREAMINFO inválido (rate=$sampleRate ch=$channels bits=$bitDepth)"
                release()
                return false
            }
            frameBuf = IntArray(DECODE_FRAMES * channels)
            true
        } catch (t: Throwable) {
            lastError = "prepare: ${t.javaClass.simpleName}: ${t.message}"
            release()
            false
        }
    }

    /** El formato se conoce apenas tras [prepare] (dr_flac lee el STREAMINFO). */
    override fun awaitFormat(timeoutMs: Long): Boolean {
        val ok = handle != 0L && format != null
        if (!ok && lastError == null) lastError = "formato no disponible tras prepare"
        return ok
    }

    override fun decodeNext(dst: ByteArray): Int {
        val h = handle
        if (h == 0L) return -2
        val buf = frameBuf ?: return -2
        val ch = channels
        if (ch <= 0) return -2
        val maxByDst = dst.size / (ch * 4)
        if (maxByDst <= 0) return -2
        val maxFrames = minOf(DECODE_FRAMES, maxByDst)
        val read = try {
            nativeReadS32(h, maxFrames, buf)
        } catch (_: Throwable) {
            -2
        }
        when {
            read < 0 -> return -2
            read == 0 -> return -1 // EOF
        }
        // Empaqueta int32 (left-aligned) a little-endian en dst.
        val samples = read * ch
        val bytes = samples * 4
        if (bytes > dst.size) return -2
        val bb = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) {
            bb.putInt(buf[i])
        }
        return bytes
    }

    override fun seekToMs(ms: Long): Boolean {
        val h = handle
        if (h == 0L || sampleRate <= 0) return false
        val frame = ms.coerceAtLeast(0L) * sampleRate / 1000L
        return try {
            nativeSeekToFrame(h, frame)
        } catch (_: Throwable) {
            false
        }
    }

    override fun release() {
        val h = handle
        if (h != 0L) {
            try {
                nativeClose(h) // drflac_free + close dup interno
            } catch (_: Throwable) {
            }
            handle = 0L
        }
        closePfd()
        frameBuf = null
        sampleRate = 0
        channels = 0
        bitDepth = 0
    }

    private fun closePfd() {
        try {
            pfd?.close()
        } catch (_: Throwable) {
        }
        pfd = null
    }

    private fun encForBits(bits: Int): Int = when (bits) {
        8 -> AudioFormat.ENCODING_PCM_8BIT
        16 -> AudioFormat.ENCODING_PCM_16BIT
        24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
        32 -> AudioFormat.ENCODING_PCM_32BIT
        else -> AudioFormat.ENCODING_PCM_16BIT
    }
}