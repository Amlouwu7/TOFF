package com.amlouwu7.toff.library

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns

/**
 * Biblioteca local SIN root (Fase 1).
 *
 * Fuentes:
 * - [scanMediaStore]: MediaStore.Audio con READ_MEDIA_AUDIO (API 33+) o
 *   READ_EXTERNAL_STORAGE (API ≤32).
 * - [scanDocumentTree]: árbol SAF elegido con ACTION_OPEN_DOCUMENT_TREE
 *   (requiere permiso persistable concedido por el picker).
 *
 * Prohibido (y ausente): hardcodear /data/media/0, usar `su`, chroot o
 * cualquier ruta privilegiada. Las [Track.uri] devueltas son content:// y
 * document://, que el decodificador abre vía ContentResolver.
 */
class LibraryRepository(private val context: Context) {

    companion object {
        /**
         * Marcas de ruta (subcadena, case-insensitive) de carpetas que no son
         * música de escucha: sonidos de notificación, alarma, ringtone y el
         * buzón de WhatsApp. Solo afecta al escaneo MediaStore; el selector de
         * carpeta SAF queda intacto.
         */
        private val EXCLUDED_PATH_MARKERS = listOf(
            "/WhatsApp Audio",
            "/WhatsApp/Media/WhatsApp Audio",
            "/Notifications",
            "/Ringtones",
            "/Alarms",
            "/Podcasts"
        )

        /** Duración mínima (ms) para considerar una pista "música" y no un clip. */
        private const val MIN_DURATION_MS = 15_000L
    }

    /** Escanea la biblioteca completa vía MediaStore (orden alfabético). */
    fun scanMediaStore(limit: Int = 5000): List<Track> {
        val out = ArrayList<Track>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATA
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                sortOrder
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val dataCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                while (c.moveToNext() && out.size < limit) {
                    val id = c.getLong(idCol)
                    val durationMs = c.getLong(durCol)
                    val path = c.getString(dataCol).orEmpty()

                    // Filtro de basura (solo pruebas limpias): carpetas de
                    // notificación/alarma/ringtone/WhatsApp Audio y clips < 15 s.
                    if (isExcludedPath(path)) continue
                    if (durationMs in 1 until MIN_DURATION_MS) continue

                    val uri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id
                    )
                    out.add(
                        Track(
                            id = id,
                            uri = uri,
                            title = c.getString(titleCol).orEmpty(),
                            artist = c.getString(artistCol).orEmpty(),
                            album = c.getString(albumCol).orEmpty(),
                            durationMs = durationMs,
                            displayName = c.getString(nameCol).orEmpty(),
                            sizeBytes = c.getLong(sizeCol)
                        )
                    )
                }
            }
        } catch (_: Throwable) {
            // Sin permiso o MediaStore no disponible: biblioteca vacía.
        }
        return out
    }

    private fun isExcludedPath(path: String): Boolean {
        if (path.isBlank()) return false
        return EXCLUDED_PATH_MARKERS.any { path.contains(it, ignoreCase = true) }
    }

    /**
     * Escanea recursivamente un árbol SAF (máx. 8 niveles de profundidad).
     * Solo incluye documentos con MIME de tipo audio. La duración no está
     * disponible en SAF (0); el servicio la completa vía MediaMetadataRetriever.
     */
    fun scanDocumentTree(treeUri: Uri, limit: Int = 2000): List<Track> {
        val out = ArrayList<Track>()
        try {
            val rootId = DocumentsContract.getTreeDocumentId(treeUri)
            scanTreeLevel(treeUri, rootId, out, 0, limit)
        } catch (_: Throwable) {
        }
        return out
    }

    private fun scanTreeLevel(
        treeUri: Uri,
        parentId: String,
        out: MutableList<Track>,
        depth: Int,
        limit: Int
    ) {
        if (depth > 8 || out.size >= limit) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            while (c.moveToNext() && out.size < limit) {
                val docId = c.getString(idCol) ?: continue
                val mime = c.getString(mimeCol).orEmpty()
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    scanTreeLevel(treeUri, docId, out, depth + 1, limit)
                } else if (mime.startsWith("audio/", ignoreCase = true)) {
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val name = c.getString(nameCol).orEmpty()
                    val size = c.getLong(sizeCol)
                    val sizeNull = c.isNull(sizeCol)
                    out.add(
                        Track(
                            id = docId.hashCode().toLong(),
                            uri = docUri,
                            title = name.substringBeforeLast('.', name),
                            artist = "",
                            album = "",
                            durationMs = 0L,
                            displayName = name,
                            sizeBytes = if (sizeNull) 0L else size
                        )
                    )
                }
            }
        }
    }

    /** Nombre legible de un URI de documento (para depuración/UI). */
    fun displayNameOf(uri: Uri): String {
        return try {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else uri.toString()
            } ?: uri.toString()
        } catch (_: Throwable) {
            uri.toString()
        }
    }
}
