package com.amlouwu7.toff.library

import android.net.Uri

/**
 * Pista de música de la biblioteca local.
 *
 * [id] es el _id de MediaStore, o el hashCode del documentId SAF (negativo no
 * es necesario; solo debe ser estable). [uri] es un content:// de MediaStore
 * o un document:// de SAF: nunca una ruta /data/media/0 (sin root).
 */
data class Track(
    val id: Long,
    val uri: Uri,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val displayName: String,
    val sizeBytes: Long = 0L,
    /** Ruta real si MediaStore la expone (solo para buscar .lrc/cover locales best-effort). */
    val filePath: String = ""
) {
    override fun toString(): String =
        if (artist.isBlank()) title else "$title — $artist"
}
