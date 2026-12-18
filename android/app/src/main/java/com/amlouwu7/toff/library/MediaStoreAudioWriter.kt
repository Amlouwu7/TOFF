package com.amlouwu7.toff.library

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.InputStream

/**
 * Guardado de audio descargado SIN root (Fase 2).
 *
 * Estrategias, en orden:
 * 1. [safTreeUri] != null → documento creado en el árbol SAF elegido por el
 *    usuario (ACTION_OPEN_DOCUMENT_TREE + permiso persistable).
 * 2. API 29+ → MediaStore.Audio.Media con RELATIVE_PATH="Music/TOFF" e
 *    IS_PENDING=1 → escribir → IS_PENDING=0 (el escáner indexa el archivo).
 * 3. API 26-28 → escritura directa en la música pública
 *    (Environment.getExternalStorageDirectory()/Music/TOFF, requiere
 *    WRITE_EXTERNAL_STORAGE ya declarada) + MediaScannerConnection.
 *
 * Nunca se hardcodea /data/media/0 ni se usa su/chroot.
 */
object MediaStoreAudioWriter {

    private const val TAG = "MediaStoreAudioWriter"
    const val RELATIVE_DIR = "Music/TOFF"

    data class SaveResult(
        val success: Boolean,
        val uri: Uri?,
        val absolutePath: String?,
        val message: String
    )

    /**
     * Escribe [source] (consumido por completo) en el destino adecuado con el
     * nombre [displayName] (con extensión) y MIME [mime].
     */
    fun saveAudio(
        context: Context,
        source: InputStream,
        displayName: String,
        mime: String,
        safTreeUri: Uri? = null
    ): SaveResult {
        return try {
            when {
                safTreeUri != null -> saveToSaf(context, source, displayName, mime, safTreeUri)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    saveToMediaStore(context, source, displayName, mime)
                else -> saveToLegacyPublic(context, source, displayName, mime)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "saveAudio falló", t)
            SaveResult(false, null, null, "Error al guardar: ${t.javaClass.simpleName}")
        }
    }

    // --- SAF (carpeta configurada por el usuario) ---

    private fun saveToSaf(
        context: Context,
        source: InputStream,
        displayName: String,
        mime: String,
        treeUri: Uri
    ): SaveResult {
        val docUri = DocumentsContract.createDocument(
            context.contentResolver, treeUri, mime, displayName
        ) ?: return SaveResult(false, null, null, "SAF: no se pudo crear el documento")
        context.contentResolver.openOutputStream(docUri, "wt")?.use { out ->
            source.copyTo(out)
        } ?: return SaveResult(false, docUri, null, "SAF: no se pudo abrir el stream")
        // Dispara el índice de MediaStore si el árbol vive en almacenamiento compartido.
        triggerScan(context, docUri, mime)
        return SaveResult(true, docUri, null, "Guardado en carpeta SAF")
    }

    // --- MediaStore (API 29+): RELATIVE_PATH Music/TOFF, IS_PENDING 1 -> 0 ---

    private fun saveToMediaStore(
        context: Context,
        source: InputStream,
        displayName: String,
        mime: String
    ): SaveResult {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, RELATIVE_DIR)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val insertUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: return SaveResult(false, null, null, "MediaStore: insert rechazado")
        val out = resolver.openOutputStream(insertUri)
        if (out == null) {
            resolver.delete(insertUri, null, null)
            return SaveResult(false, insertUri, null, "MediaStore: no se pudo abrir el stream")
        }
        try {
            out.use { source.copyTo(it) }
        } catch (t: Throwable) {
            // Escritura interrumpida: borrar la fila pending para no dejar basura.
            try {
                resolver.delete(insertUri, null, null)
            } catch (_: Throwable) {
            }
            throw t
        }
        values.clear()
        values.put(MediaStore.Audio.Media.IS_PENDING, 0)
        resolver.update(insertUri, values, null, null)
        return SaveResult(true, insertUri, null, "Guardado en Music/TOFF (MediaStore)")
    }

    // --- Legacy API 26-28: música pública + MediaScannerConnection ---

    private fun saveToLegacyPublic(
        context: Context,
        source: InputStream,
        displayName: String,
        mime: String
    ): SaveResult {
        val dir = File(
            Environment.getExternalStorageDirectory(),
            RELATIVE_DIR
        )
        if (!dir.exists() && !dir.mkdirs()) {
            return SaveResult(false, null, null, "Legacy: no se pudo crear $RELATIVE_DIR")
        }
        var file = File(dir, displayName)
        var base = displayName.substringBeforeLast('.', displayName)
        var ext = displayName.substringAfterLast('.', "")
        var n = 1
        while (file.exists()) {
            val name = if (ext.isNotEmpty()) "$base ($n).$ext" else "$base ($n)"
            file = File(dir, name)
            n++
        }
        file.outputStream().use { out -> source.copyTo(out) }
        val uri = Uri.fromFile(file)
        triggerScan(context, uri, mime)
        return SaveResult(true, uri, file.absolutePath, "Guardado en $RELATIVE_DIR")
    }

    private fun triggerScan(context: Context, uri: Uri, mime: String) {
        try {
            val path = uri.path
            if (path != null) {
                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(mime), null)
            }
        } catch (_: Throwable) {
        }
    }

    /** Nombre de archivo limpio "Artista - Título.ext" (sanitizado). */
    fun cleanFileName(artist: String, title: String, ext: String): String {
        val raw = listOf(artist.trim(), title.trim())
            .filter { it.isNotEmpty() }
            .joinToString(" - ")
            .ifBlank { "TOFF track" }
        val sanitized = raw
            .replace(Regex("[\\\\/:*?\"<>|\r\n\t]+"), " ")
            .replace(Regex(" {2,}"), " ")
            .trim()
            .trimStart('.', ' ')
            .let { if (it.length > 120) it.substring(0, 120).trimEnd() else it }
            .ifBlank { "TOFF track" }
        return if (ext.isNotEmpty()) "$sanitized.$ext" else sanitized
    }
}
