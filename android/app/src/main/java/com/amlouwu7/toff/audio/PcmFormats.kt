package com.amlouwu7.toff.audio

import android.media.AudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Helpers de formato PCM compartidos por backends y decodificadores.
 */
internal object PcmFormats {

    /** Canal mono/estéreo para AudioTrack/AudioFormat (mask de salida). */
    fun channelMaskFor(channelCount: Int): Int = when {
        channelCount <= 1 -> AudioFormat.CHANNEL_OUT_MONO
        else -> AudioFormat.CHANNEL_OUT_STEREO
    }

    /**
     * Devuelve la codificación PCM tal cual si AudioTrack la soporta de forma
     * nativa (16-bit, 24-bit packed, float, 8-bit); null si habría que
     * convertir.
     */
    fun nativeEncodingFor(encoding: Int): Int? = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT,
        AudioFormat.ENCODING_PCM_16BIT,
        AudioFormat.ENCODING_PCM_24BIT_PACKED,
        AudioFormat.ENCODING_PCM_FLOAT -> encoding
        else -> null
    }

    /** Bytes por muestra (con decodificación de 24-bit packed como 3 bytes). */
    fun bytesPerSample(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> 2
    }
}

/**
 * Conversor de PCM usado solo como último recurso cuando el formato de
 * origen no es soportado nativamente por el backend elegido (p. ej. un
 * backend bit-perfect que exige el formato exacto cae a AudioTrack, que
 * puede necesitar convertir a 16-bit).
 *
 * En la ruta bit-perfect no debe aplicarse nunca: el dato llega intacto.
 */
object PcmConverter {

    /**
     * Convierte [size] bytes de [src] de [from] a [to] (constantes
     * [AudioFormat]). Si from == to devuelve la misma referencia.
     */
    fun convert(src: ByteArray, size: Int, from: Int, to: Int): ByteArray {
        if (from == to || size <= 0) return src
        val srcBytes = PcmFormats.bytesPerSample(from)
        val frames = size / maxOf(1, srcBytes)
        if (frames <= 0) return ByteArray(0)
        val dstBytes = PcmFormats.bytesPerSample(to)
        val out = ByteArray(frames * dstBytes)
        val inBuf = ByteBuffer.wrap(src, 0, size).order(ByteOrder.LITTLE_ENDIAN)
        val outBuf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until frames) {
            val base = i * srcBytes
            when (from) {
                AudioFormat.ENCODING_PCM_8BIT -> {
                    val s = ((src[base].toInt() and 0xFF) - 128) shl 8
                    writeSample(outBuf, to, s)
                }
                AudioFormat.ENCODING_PCM_16BIT -> {
                    val s = inBuf.getShort(base).toInt()
                    writeSample(outBuf, to, s)
                }
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                    val b0 = src[base].toInt() and 0xFF
                    val b1 = src[base + 1].toInt()
                    val b2 = src[base + 2].toInt()
                    var s = (b2 shl 16) or (b1 shl 8) or b0
                    if (s and 0x800000 != 0) s = s or -0x1000000 // sign extend 24->32
                    s = s shr 8 // alinear a 16 bits lógicos para writeSample
                    writeSample(outBuf, to, s)
                }
                AudioFormat.ENCODING_PCM_FLOAT -> {
                    val f = inBuf.getFloat(base)
                    val s = (f.coerceIn(-1f, 1f) * 32767f).roundToInt()
                    writeSample(outBuf, to, s)
                }
                AudioFormat.ENCODING_PCM_32BIT -> {
                    val s32 = inBuf.getInt(base)
                    if (to == AudioFormat.ENCODING_PCM_FLOAT) {
                        outBuf.putFloat(s32 / 2147483648f)
                    } else {
                        writeSample(outBuf, to, s32 shr 16)
                    }
                }
                else -> {
                    // Desconocido: asumir 16-bit LE (best effort).
                    val s = inBuf.getShort(base).toInt()
                    writeSample(outBuf, to, s)
                }
            }
        }
        return out
    }

    private fun writeSample(outBuf: ByteBuffer, to: Int, s16: Int) {
        when (to) {
            AudioFormat.ENCODING_PCM_8BIT ->
                outBuf.put((((s16 shr 8) + 128) and 0xFF).toByte())
            AudioFormat.ENCODING_PCM_16BIT ->
                outBuf.putShort(s16.coerceIn(-32768, 32767).toShort())
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val v = s16 shl 8
                outBuf.put((v and 0xFF).toByte())
                outBuf.put(((v shr 8) and 0xFF).toByte())
                outBuf.put(((v shr 16) and 0xFF).toByte())
            }
            AudioFormat.ENCODING_PCM_FLOAT ->
                outBuf.putFloat(s16 / 32768f)
            else ->
                outBuf.putShort(s16.coerceIn(-32768, 32767).toShort())
        }
    }

    /** Utilidad de diagnóstico: pico absoluto de una muestra 16-bit. */
    fun peak16(raw: ByteArray): Int {
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        var peak = 0
        for (i in 0 until raw.size / 2) {
            val v = abs(bb.getShort(i * 2).toInt())
            if (v > peak) peak = v
        }
        return peak
    }
}
