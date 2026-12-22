package com.amlouwu7.toff.metadata

import android.content.Context
import android.media.MediaMetadataRetriever
import com.amlouwu7.toff.library.Track
import java.io.File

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

    /**
     * Nombres de carpeta contenedores que MediaStore suele devolver como
     * ALBUM cuando el archivo no tiene tag: nunca son un álbum real.
     */
    private val GENERIC_FOLDER_NAMES = setOf(
        "toff", "music", "música", "musica", "download", "downloads",
        "descargas", "audio", "audios", "flac", "flacs", "songs",
        "media", "storage", "emulated", "0", "documents", "documentos",
        "recordings", "grabaciones", "mi música", "mi musica", "dcim"
    )

    fun cleanTag(raw: String?): String {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return ""
        if (UNKNOWN_LITERALS.contains(v.lowercase())) return ""
        if (v.startsWith("<") && v.endsWith(">") && v.length <= 12) return ""
        return v
    }

    /** ¿[name] es un nombre genérico de carpeta contenedora (no un álbum)? */
    fun isGenericFolderName(name: String?): Boolean {
        val n = name?.trim()?.lowercase().orEmpty()
        return n.isNotEmpty() && GENERIC_FOLDER_NAMES.contains(n)
    }

    /**
     * ¿[album] coincide con el nombre de la carpeta padre de [filePath] o es
     * un nombre genérico tipo "TOFF"/"Music"/"Download"?
     */
    fun isFolderLikeAlbum(album: String?, filePath: String = ""): Boolean {
        val a = album?.trim()?.lowercase().orEmpty()
        if (a.isEmpty()) return false
        if (GENERIC_FOLDER_NAMES.contains(a)) return true
        val path = filePath.trim()
        if (path.isNotEmpty()) {
            val parentName = try {
                File(path).parentFile?.name
            } catch (_: Throwable) {
                null
            }
            if (!parentName.isNullOrBlank() && a == parentName.trim().lowercase()) return true
        }
        return false
    }

    /** Limpia un ALBUM y descarta falsos álbumes derivados de la carpeta. */
    fun cleanAlbum(raw: String?, filePath: String = ""): String {
        val v = cleanTag(raw)
        if (v.isEmpty()) return ""
        return if (isFolderLikeAlbum(v, filePath)) "" else v
    }

    /**
     * Detecta el patrón "Artista - Título" usando el PRIMER separador " - ".
     * Devuelve (artist, title) o null si no aplica.
     */
    fun splitArtistTitle(raw: String): Pair<String, String>? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val idx = s.indexOf(" - ")
        if (idx <= 0) return null
        val artist = s.substring(0, idx).trim()
        val title = s.substring(idx + 3).trim()
        if (artist.isEmpty() || title.isEmpty()) return null
        return artist to title
    }

    fun needsLookup(track: Track): Boolean {
        val album = cleanTag(track.album)
        return cleanTag(track.title).isEmpty() ||
            cleanTag(track.artist).isEmpty() ||
            album.isEmpty() ||
            isFolderLikeAlbum(album, track.filePath) ||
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
                album = cleanAlbum(
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                    track.filePath
                )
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
                if (album.isEmpty()) album = cleanAlbum(info.comment("ALBUM"), track.filePath)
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
        val cleanAlbum = cleanAlbum(track.album, track.filePath)
        val fallbackTitle = track.displayName.substringBeforeLast('.', track.displayName).trim()
        var title = when {
            cleanTitle.isEmpty() -> tags.title.ifEmpty { fallbackTitle.ifEmpty { "Sin título" } }
            cleanTitle.equals(fallbackTitle, ignoreCase = true) && tags.title.isNotEmpty() -> tags.title
            else -> cleanTitle
        }
        var artist = cleanArtist.ifEmpty { tags.artist }
        if (artist.isEmpty()) {
            // Recupera "Artista - Título" del título o del nombre de archivo.
            for (cand in listOf(cleanTitle, fallbackTitle, title)) {
                if (cand.isEmpty() || cand == "Sin título") continue
                val split = splitArtistTitle(cand) ?: continue
                val wasFromCandidate = title.isEmpty() ||
                    title.equals(cand, ignoreCase = true) ||
                    cleanTitle.isEmpty() ||
                    title.equals(fallbackTitle, ignoreCase = true)
                artist = split.first
                if (wasFromCandidate) title = split.second
                break
            }
        }
        val album = cleanAlbum.ifEmpty { tags.album }
        val out = track.copy(
            title = title,
            artist = artist,
            album = album,
            durationMs = if (track.durationMs > 0L) track.durationMs else tags.durationMs
        )
        return if (out == track) track else out
    }
}
