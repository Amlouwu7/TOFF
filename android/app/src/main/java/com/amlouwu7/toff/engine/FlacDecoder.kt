package com.amlouwu7.toff.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaFormat
import android.net.Uri
import com.amlouwu7.toff.audio.PcmFormat

/**
 * Decodificador FLAC con APIs nativas de Android (MediaExtractor +
 * MediaCodec "audio/flac").
 *
 * Preservación de 24-bit reales (Fase 2.1):
 * - Lee el formato REAL de origen (bitDepth/sampleRate/canales) del bloque
 *   STREAMINFO de la cabecera .flac ([FlacStreamInfo]) y lo expone en
 *   [sourceFormat], sin confiar solo en MediaCodec.
 * - Si la fuente es >16-bit, pide al codec una salida de mayor precisión
 *   (KEY_PCM_ENCODING = ENCODING_PCM_24BIT_PACKED) al configurar; si el codec
 *   lo rechaza, reintenta sin la petición (nunca se rompe la reproducción).
 * - El formato de salida reportado es el REAL que entrega el codec
 *   (INFO_OUTPUT_FORMAT_CHANGED), de modo que si aún así viniera a 16-bit el
 *   motor puede diagnosticar "[truncado por codec]" comparándolo con
 *   [sourceFormat].
 */
class FlacDecoder : MediaCodecPcmDecoder() {

    override val targetMime: String = "audio/flac"

    private var _sourceFormat: PcmFormat? = null
    override val sourceFormat: PcmFormat? get() = _sourceFormat

    @Volatile
    private var requestHighPrecision = false

    override fun prepare(context: Context, uri: Uri): Boolean {
        // 1) Formato real de origen desde STREAMINFO (cabecera del .flac).
        _sourceFormat = readSourceFormat(context, uri)
        val srcBits = _sourceFormat?.bitsPerSample ?: 0

        // 2) Si la fuente es >16-bit, intentar pedir 24-bit packed al codec.
        if (srcBits > 16) {
            requestHighPrecision = true
            if (super.prepare(context, uri)) return true
            // El codec pudo rechazar KEY_PCM_ENCODING en la entrada: reintentar
            // sin la petición (super.prepare() reinicia el estado interno).
            requestHighPrecision = false
        }
        return super.prepare(context, uri)
    }

    override fun configureFormat(base: MediaFormat): MediaFormat {
        if (requestHighPrecision) {
            return try {
                base.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_24BIT_PACKED)
                base
            } catch (_: Throwable) {
                base
            }
        }
        return base
    }

    /** Lee los primeros 42 bytes y parsea el STREAMINFO → PcmFormat de origen. */
    private fun readSourceFormat(context: Context, uri: Uri): PcmFormat? {
        return try {
            val head = context.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(42)
                var n = 0
                while (n < buf.size) {
                    val r = input.read(buf, n, buf.size - n)
                    if (r <= 0) break
                    n += r
                }
                if (n >= buf.size) buf else null
            } ?: return null
            val info = FlacStreamInfo.parseFromHead(head) ?: return null
            val enc = when (info.bitDepth) {
                8 -> AudioFormat.ENCODING_PCM_8BIT
                16 -> AudioFormat.ENCODING_PCM_16BIT
                24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                32 -> AudioFormat.ENCODING_PCM_32BIT
                else -> AudioFormat.ENCODING_PCM_16BIT
            }
            PcmFormat(info.sampleRate, info.channels, enc)
        } catch (_: Throwable) {
            null
        }
    }
}
