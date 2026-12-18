package com.amlouwu7.toff.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

/**
 * Crea el decodificador adecuado para una pista inspeccionando sus pistas de
 * audio reales (no por extensión): FLAC, AC-4 o AAC/M4A.
 *
 * Devuelve null si el formato no está soportado en la Fase 1 (p. ej. MP3 u
 * Opus); el motor omite la pista y continúa con la siguiente.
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
