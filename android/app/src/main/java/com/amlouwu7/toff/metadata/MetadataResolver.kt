package com.amlouwu7.toff.metadata

import android.content.Context
import android.media.MediaMetadataRetriever
import com.amlouwu7.toff.library.Track

/**
 * Metadatos reales de una pista (TITLE / ARTIST / ALBUM / duración).
 *
 * MediaStore devuelve a veces el literal "<unknown>" y las pistas SAF llegan
 * sin artista/álbum. Aquí se limpian esos centinelas y se completa con
 * MediaMetadataRetriever y, como respaldo para FLAC, con los Vorbis comments
 * del bloque VORBIS_COMMENT (FlacTags). Así la tarjeta «Now Playing», la
 * búsqueda y las consultas a LRCLIB / carátulas usan datos reales.
 */
object MetadataResolver {

    data class Tags(
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val durationMs: Long = 0L
    )

    private val UNKNOWN_LITERALS = setOf(
        "", "<unknown>", "unknown", "unknown artist", "unknown album",
        "artista desconocido", "álbum desconocido", "album desconocido",
        "null", "none", "n/a", "va"
    )

    fun cleanTag(raw: String?): String {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return ""
        if (UNKNOWN_LITERALS.contains(v.lowercase())) return ""
        if (v.startsWith("<") && v.endsWith(">") && v.length <= 12) return ""
        return v
    }

    fun needsLookup(track: Track): Boolean {
        return cleanTag(track.title).isEmpty() ||
            cleanTag(track.artist).isEmpty() ||
            cleanTag(track.album).isEmpty() ||
            track.durationMs <= 0L
    }

    fun readTags(context: Context, track: Track): Tags {
        var title = ""
        var artist = ""
        var album = ""
        var duration = 0L
        try {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, track.uri)
                title = cleanTag(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE))
                artist = cleanTag(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST))
                if (artist.isEmpty()) {
                    artist = cleanTag(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST))
                }
                album = cleanTag(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM))
                duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
            } finally {
                try {
                    mmr.release()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }

        // Respaldo para FLAC: tags Vorbis reales cuando el retriever no los da.
        if (title.isEmpty() || artist.isEmpty() || album.isEmpty()) {
            val info = FlacTags.read(context, track.uri)
            if (info != null) {
                if (title.isEmpty()) title = cleanTag(info.comment("TITLE"))
                if (artist.isEmpty()) {
                    artist = cleanTag(info.comment("ARTIST", "ALBUMARTIST", "ALBUM ARTIST"))
                }
                if (album.isEmpty()) album = cleanTag(info.comment("ALBUM"))
            }
        }
        return Tags(title, artist, album, duration)
    }

    /**
     * Devuelve una copia de [track] con los campos que falten/estén
     * "<unknown>" completados desde los tags reales. Si no hace falta mirar
     * el archivo devuelve la misma instancia.
     */
    fun resolve(context: Context, track: Track): Track {
        if (!needsLookup(track)) return track
        val tags = readTags(context, track)
        val cleanTitle = cleanTag(track.title)
        val cleanArtist = cleanTag(track.artist)
        val cleanAlbum = cleanTag(track.album)
        val fallbackTitle = track.displayName.substringBeforeLast('.', track.displayName).trim()
        val title = when {
            cleanTitle.isEmpty() -> tags.title.ifEmpty { fallbackTitle.ifEmpty { "Sin título" } }
            cleanTitle.equals(fallbackTitle, ignoreCase = true) && tags.title.isNotEmpty() -> tags.title
            else -> cleanTitle
        }
        val out = track.copy(
            title = title,
            artist = cleanArtist.ifEmpty { tags.artist },
            album = cleanAlbum.ifEmpty { tags.album },
            durationMs = if (track.durationMs > 0L) track.durationMs else tags.durationMs
        )
        return if (out == track) track else out
    }
}
