package com.amlouwu7.toff.library

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.amlouwu7.toff.metadata.MetadataResolver

/**
 * Biblioteca local SIN root (Fase 1).
 *
 * Fuentes:
 * - [scanMediaStore]: MediaStore.Audio. El escaneo es a prueba de balas:
 *   columnas opcionales con índice seguro, filtro por fila con try/catch y
 *   conteos en logcat ([TAG]) para diagnosticar listas vacías.
 * - [scanDocumentTree]: árbol SAF elegido con ACTION_OPEN_DOCUMENT_TREE
 *   (requiere permiso persistable concedido por el picker).
 *
 * El filtro de basura es estrictamente EXCLUYENTE y null-safe (nunca oculta
 * música real): solo descarta rutas de carpetas known-junk y duraciones
 * conocidas < 15 s. No se usa IS_MUSIC como corte SQL (varía por OEM/estado
 * del escáner y ocultaba música legítima); la basura restante queda cubierta
 * por las rutas excluidas + la regla de duración.
 *
 * Prohibido (y ausente): hardcodear /data/media/0, usar `su`, chroot o
 * cualquier ruta privilegiada. Las [Track.uri] devueltas son content:// y
 * document://, que el decodificador abre vía ContentResolver.
 */
class LibraryRepository(private val context: Context) {

    companion object {
        const val TAG = "LibraryRepository"

        /**
         * Nombres de carpeta considerados basura (notificación, alarma,
         * ringtone, podcasts y buzón de WhatsApp). Se comparan contra cada
         * SEGMENTO exacto de la ruta (no como substring) para no excluir por
         * error música legítima: "Music", "TOFF", "Download" ni ningún otro
         * segmento ajeno matchean esta lista. Solo afecta al escaneo
         * MediaStore; el selector de carpeta SAF queda intacto.
         */
        private val EXCLUDED_FOLDER_NAMES = setOf(
            "WhatsApp Audio",
            "Notifications",
            "Ringtones",
            "Alarms",
            "Podcasts"
        )

        /** Duración mínima (ms) para considerar una pista "música" y no un clip. */
        private const val MIN_DURATION_MS = 15_000L
    }

    /** Conteos del último escaneo MediaStore, visibles en la UI (sin logcat). */
    data class ScanStats(
        val totalRows: Int,
        val excludedByPath: Int,
        val excludedShort: Int,
        val rowErrors: Int,
        val queryError: String?
    )

    /** Resultado del escaneo: pistas + conteos de diagnóstico. */
    data class ScanResult(val tracks: List<Track>, val stats: ScanStats)

    /**
     * Escanea la biblioteca completa vía MediaStore (orden alfabético).
     * Null-safe: DATA/DURATION/ etc. NULL no descartan la fila; cualquier
     * error por fila se registra y se continúa.
     */
    fun scanMediaStore(limit: Int = 5000): List<Track> =
        scanMediaStoreWithStats(limit).tracks

    /** Como [scanMediaStore] pero expone los conteos para el diagnóstico en pantalla. */
    fun scanMediaStoreWithStats(limit: Int = 5000): ScanResult {
        val out = ArrayList<Track>()
        var total = 0
        var excludedPath = 0
        var excludedShort = 0
        var rowErrors = 0
        var queryError: String? = null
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
        // Sin selección SQL: IS_MUSIC != 0 ocultaba música real en algunos
        // dispositivos/estados del escáner. La basura se filtra en memoria.
        val sortOrder = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndex(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                val albumCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val durCol = c.getColumnIndex(MediaStore.Audio.Media.DURATION)
                val nameCol = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val dataCol = c.getColumnIndex(MediaStore.Audio.Media.DATA)
                while (c.moveToNext() && out.size < limit) {
                    try {
                        total++
                        val id = c.getLong(idCol)
                        val durationMs = safeLong(c, durCol)
                        val path = safeString(c, dataCol)

                        // Filtro de basura EXCLUYENTE y null-safe.
                        if (isExcludedPath(path)) {
                            excludedPath++
                            continue
                        }
                        if (durationMs in 1 until MIN_DURATION_MS) {
                            excludedShort++
                            continue
                        }

                        val uri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id
                        )
                        val raw = Track(
                            id = id,
                            uri = uri,
                            title = MetadataResolver.cleanTag(safeString(c, titleCol)),
                            artist = MetadataResolver.cleanTag(safeString(c, artistCol)),
                            album = MetadataResolver.cleanTag(safeString(c, albumCol)),
                            durationMs = durationMs,
                            displayName = safeString(c, nameCol).ifBlank { "track-$id" },
                            sizeBytes = safeLong(c, sizeCol),
                            filePath = path
                        )
                        // Completa <unknown>/vacíos con TITLE/ARTIST/ALBUM reales
                        // (MediaMetadataRetriever + Vorbis comments FLAC).
                        out.add(MetadataResolver.resolve(context, raw))
                    } catch (row: Throwable) {
                        // Una fila mala nunca debe vaciar el escaneo completo.
                        rowErrors++
                        Log.w(TAG, "fila omitida", row)
                    }
                }
            }
        } catch (t: Throwable) {
            queryError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "scanMediaStore: query falló (¿permiso READ_MEDIA_AUDIO?)", t)
        }
        val stats = ScanStats(
            totalRows = total,
            excludedByPath = excludedPath,
            excludedShort = excludedShort,
            rowErrors = rowErrors,
            queryError = queryError
        )
        Log.i(
            TAG,
            "scanMediaStore: filas=$total excluidasRuta=$excludedPath " +
                "cortas=<15s:$excludedShort erroresFila=$rowErrors " +
                "conservadas=${out.size} queryError=$queryError"
        )
        return ScanResult(out, stats)
    }

    /**
     * Refresco automático tras una descarga: [MediaStoreAudioWriter] ya hizo
     * visible el archivo (IS_PENDING=0 o MediaScannerConnection); este método
     * devuelve la lista actualizada para recargar UI/cola.
     */
    fun refreshAfterDownload(): List<Track> = scanMediaStore()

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
        } catch (t: Throwable) {
            Log.w(TAG, "scanDocumentTree falló", t)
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
            val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (c.moveToNext() && out.size < limit) {
                try {
                    val docId = safeString(c, idCol)
                    if (docId.isBlank()) continue
                    val mime = safeString(c, mimeCol)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        scanTreeLevel(treeUri, docId, out, depth + 1, limit)
                    } else if (mime.startsWith("audio/", ignoreCase = true)) {
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                        val name = safeString(c, nameCol).ifBlank { docId }
                        val size = safeLong(c, sizeCol)
                        val raw = Track(
                            id = docId.hashCode().toLong(),
                            uri = docUri,
                            title = "",
                            artist = "",
                            album = "",
                            durationMs = 0L,
                            displayName = name,
                            sizeBytes = size
                        )
                        out.add(MetadataResolver.resolve(context, raw))
                    }
                } catch (row: Throwable) {
                    Log.w(TAG, "fila SAF omitida", row)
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

    // --- Helpers null-safe ---

    private fun safeString(c: Cursor, idx: Int): String {
        if (idx < 0) return ""
        return try {
            c.getString(idx).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun safeLong(c: Cursor, idx: Int): Long {
        if (idx < 0) return 0L
        return try {
            c.getLong(idx)
        } catch (_: Throwable) {
            0L
        }
    }

    /**
     * Exclude solo si ALGÚN segmento de la ruta coincide exactamente con un
     * nombre de carpeta basura. Un substring amplio daba falsos positivos
     * (p. ej. "Download/RingtonesBackup/" quedaba excluido por contener
     * "/Ringtones"); con segmentos exactos eso ya no ocurre.
     */
    private fun isExcludedPath(path: String): Boolean {
        if (path.isBlank()) return false // DATA NULL/vacío NUNCA descarta
        return path.split('/').any { seg ->
            seg.isNotBlank() && EXCLUDED_FOLDER_NAMES.any { seg.equals(it, ignoreCase = true) }
        }
    }
}
