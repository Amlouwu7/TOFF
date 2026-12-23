package com.amlouwu7.toff.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

/**
 * Crea el decodificador adecuado para una pista inspeccionando sus pistas de
 * audio reales (no por extensión): FLAC, AC-4, AAC/M4A y, para el resto de
 * códecs de audio (MP3, Opus, ALAC, etc.), un decodificador MediaCodec
 * genérico.
 *
 * Devuelve null solo si la pista no tiene ninguna pista de audio decodable;
 * el motor omite la pista y continúa con la siguiente.
 */
object DecoderFactory {

    const val MIME_FLAC = "audio/flac"
    const val MIME_AC4 = "audio/ac4"
    const val MIME_MP4A_AAC = "audio/mp4a-latm"

    fun createFor(context: Context, uri: Uri): AudioDecoder? {
        val mime = probeAudioMime(context, uri) ?: return null
        return when {
            mime.equals(MIME_FLAC, ignoreCase = true) -> FlacDecoder()
            mime.equals(MIME_AC4, ignoreCase = true) -> Ac4Decoder()
            mime.equals(MIME_MP4A_AAC, ignoreCase = true) -> Mp4AacDecoder()
            // MP3 (audio/mpeg), Opus (audio/opus), ALAC, etc.: decodificador
            // genérico MediaCodec. Cualquier códec de audio con decoder en el
            // dispositivo se reproduce sin root.
            mime.startsWith("audio/", ignoreCase = true) -> GenericAudioDecoder(mime)
            else -> null
        }
    }

    private fun probeAudioMime(context: Context, uri: Uri): String? {
        val ext = MediaExtractor()
        return try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            pfd.use { ext.setDataSource(it.fileDescriptor) }
            for (i in 0 until ext.trackCount) {
                val f = ext.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/", ignoreCase = true)) return mime
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            try {
                ext.release()
            } catch (_: Throwable) {
            }
        }
    }
}
