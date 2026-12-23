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
        AudioFormat.ENCODING_PCM_32BIT -> 4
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
     *
     * Lee cada muestra de origen (interleaved, little-endian) a un float
     * normalizado [-1, 1] —representable sin pérdida para audio ≤24-bit— y la
     * escribe en el empaquetado de destino. Así el stride y el empaquetado
     * (8-bit unsigned, 16-bit, 24-bit packed de 3 bytes, 32-bit int, float) se
     * respetan sin perder los bits bajos del origen.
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
            // Muestra de origen → float [-1, 1] (pérdida solo >24-bit).
            val f: Float = when (from) {
                AudioFormat.ENCODING_PCM_8BIT ->
                    ((src[base].toInt() and 0xFF) - 128) / 128f
                AudioFormat.ENCODING_PCM_16BIT ->
                    inBuf.getShort(base).toFloat() / 32768f
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                    // and 0xFF en los 3 bytes: Byte de Kotlin es signed y sin
                    // enmascarar, b1/b2 >= 0x80 se sign-extendan y corrompen
                    // la muestra (p. ej. 0xFF -> 0xFFFFFFFF en vez de 0xFF).
                    val b0 = src[base].toInt() and 0xFF
                    val b1 = src[base + 1].toInt() and 0xFF
                    val b2 = src[base + 2].toInt() and 0xFF
                    var v = (b2 shl 16) or (b1 shl 8) or b0
                    if (v and 0x800000 != 0) v = v or -0x1000000 // sign-extend 24→32
                    v / 8388608f
                }
                AudioFormat.ENCODING_PCM_FLOAT ->
                    inBuf.getFloat(base)
                AudioFormat.ENCODING_PCM_32BIT ->
                    inBuf.getInt(base).toFloat() / 2147483648f
                else ->
                    inBuf.getShort(base).toFloat() / 32768f
            }
            // Float → destino.
            when (to) {
                AudioFormat.ENCODING_PCM_8BIT ->
                    outBuf.put(((f.coerceIn(-1f, 1f) * 127f).roundToInt() + 128).toByte())
                AudioFormat.ENCODING_PCM_16BIT ->
                    outBuf.putShort((f.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                    val v = (f.coerceIn(-1f, 1f) * 8388607f).roundToInt()
                    outBuf.put((v and 0xFF).toByte())
                    outBuf.put(((v shr 8) and 0xFF).toByte())
                    outBuf.put(((v shr 16) and 0xFF).toByte())
                }
                AudioFormat.ENCODING_PCM_FLOAT ->
                    outBuf.putFloat(f.coerceIn(-1f, 1f))
                AudioFormat.ENCODING_PCM_32BIT ->
                    outBuf.putInt((f.coerceIn(-1f, 1f) * 2147483647f).roundToInt())
                else ->
                    outBuf.putShort((f.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
            }
        }
        return out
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
