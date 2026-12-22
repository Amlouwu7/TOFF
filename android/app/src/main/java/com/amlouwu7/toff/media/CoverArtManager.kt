package com.amlouwu7.toff.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import com.amlouwu7.toff.library.Track
import com.amlouwu7.toff.metadata.FlacTags
import com.amlouwu7.toff.metadata.MetadataResolver
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Carátulas de álbum nativas:
 *  a) incrustada (MediaMetadataRetriever.embeddedPicture / bloque PICTURE FLAC),
 *  b) caché local en filesDir/covers/,
 *  c) descarga en segundo plano con las mismas fuentes que _fetch_cover_bytes()
 *     de alpine/toff_ui.py: Deezer (álbum y canción) + iTunes Search (respaldo).
 *
 * Los Bitmap se escalan para la tarjeta Now Playing / notificación y se
 * cachean en disco; también hay descarga en lote por álbum único.
 */
class CoverArtManager(private val context: Context) {

    data class BatchState(
        val running: Boolean = false,
        val cancelRequested: Boolean = false,
        val done: Int = 0,
        val total: Int = 0,
        val ok: Int = 0,
        val skip: Int = 0,
        val message: String = ""
    )

    companion object {
        private const val USER_AGENT = "TOFF/1.3 (Android)"
        private const val MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "ToffCovers").apply { isDaemon = true }
    }
    private val cache = ConcurrentHashMap<String, Bitmap>()
    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val pending = ConcurrentHashMap<String, CopyOnWriteArrayList<(Track, Bitmap?) -> Unit>>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val lock = Any()

    @Volatile var batchState: BatchState = BatchState()
        private set
    private var batchListener: ((BatchState) -> Unit)? = null

    private val coversDir: File by lazy {
        File(context.filesDir, "covers").apply { mkdirs() }
    }

    fun cached(track: Track): Bitmap? = cache[cacheKey(track)]

    fun invalidate(track: Track) {
        val key = cacheKey(track)
        cache.remove(key)
        missing.remove(key)
    }

    fun load(track: Track, force: Boolean = false, callback: (Track, Bitmap?) -> Unit) {
        val key = cacheKey(track)
        if (!force) {
            cache[key]?.let { bmp ->
                mainHandler.post { callback(track, bmp) }
                return
            }
            if (missing.contains(key)) {
                mainHandler.post { callback(track, null) }
                return
            }
        } else {
            missing.remove(key)
        }
        val shouldStart: Boolean
        synchronized(lock) {
            val list = pending[key] ?: CopyOnWriteArrayList<(Track, Bitmap?) -> Unit>().also {
                pending[key] = it
            }
            list.add(callback)
            shouldStart = inFlight.add(key)
        }
        if (!shouldStart) return
        executor.execute {
            val bmp = loadSync(track)
            if (bmp != null) {
                cache[key] = bmp
                missing.remove(key)
            } else {
                missing.add(key)
            }
            inFlight.remove(key)
            val cbs = pending.remove(key)
            cbs?.forEach { cb -> mainHandler.post { cb(track, bmp) } }
        }
    }

    /** Descarga en lote de carátulas para toda la biblioteca; si corre, cancela. */
    fun toggleBatch(tracks: List<Track>, listener: (BatchState) -> Unit): Boolean {
        if (batchState.running) {
            batchState = batchState.copy(cancelRequested = true, message = "Cancelando…")
            publishBatch()
            return false
        }
        if (tracks.isEmpty()) {
            batchState = BatchState(message = "Sin canciones en la biblioteca")
            mainHandler.post { listener(batchState) }
            return false
        }
        // Un trabajo por álbum/cache key único.
        val unique = LinkedHashMap<String, Track>()
        for (tr in tracks) {
            val k = cacheKey(tr)
            if (!unique.containsKey(k)) unique[k] = tr
        }
        val jobs = unique.values.toList()
        batchListener = listener
        batchState = BatchState(
            running = true, total = jobs.size, message = "Descargando carátulas: 0/${jobs.size}"
        )
        publishBatch()
        executor.execute {
            var ok = 0
            var skip = 0
            var done = 0
            try {
                for ((idx, tr) in jobs.withIndex()) {
                    if (batchState.cancelRequested) break
                    if (hasLocalCover(tr)) {
                        skip++
                    } else {
                        val bytes = embeddedBytes(tr) ?: localFolderBytes(tr) ?: fetchCoverBytes(tr)
                        if (bytes != null && bytes.isNotEmpty()) {
                            val key = cacheKey(tr)
                            if (saveCache(key, bytes)) {
                                val bmp = decodeScaled(bytes, 512)
                                if (bmp != null) {
                                    cache[key] = bmp
                                    missing.remove(key)
                                    invalidatePending(key, tr, bmp)
                                    ok++
                                }
                            }
                        }
                    }
                    done = idx + 1
                    batchState = batchState.copy(
                        done = done, ok = ok, skip = skip,
                        message = "Descargando carátulas: $done/${jobs.size} ($ok nuevas)"
                    )
                    publishBatch()
                    try {
                        Thread.sleep(100)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } finally {
                val canceled = batchState.cancelRequested
                val prefix = if (canceled) "Cancelado" else "Listo"
                batchState = batchState.copy(
                    running = false,
                    cancelRequested = false,
                    done = done, ok = ok, skip = skip,
                    message = "$prefix: $ok carátulas nuevas, $skip ya locales ($done/${jobs.size})"
                )
                publishBatch()
            }
        }
        return true
    }

    private fun invalidatePending(key: String, track: Track, bmp: Bitmap) {
        // La UI/servicio suelen pedir la carátula antes de que termine el lote;
        // al quedar cacheada, su próxima carga (o la del cambio de pista) la ve.
        val cbs = pending.remove(key)
        cbs?.forEach { cb -> mainHandler.post { cb(track, bmp) } }
    }

    private fun publishBatch() {
        val state = batchState
        val cb = batchListener ?: return
        mainHandler.post { cb(state) }
    }

    private fun hasLocalCover(track: Track): Boolean {
        val key = cacheKey(track)
        if (cache.containsKey(key)) return true
        if (File(coversDir, "$key.img").isFile) return true
        return embeddedBytes(track) != null || localFolderBytes(track) != null
    }

    private fun loadSync(track: Track): Bitmap? {
        val key = cacheKey(track)
        // (a) incrustada
        embeddedBytes(track)?.let { bytes ->
            val bmp = decodeScaled(bytes, 512)
            if (bmp != null) {
                saveCache(key, bytes)
                return bmp
            }
        }
        // (b) caché local
        decodeFile(File(coversDir, "$key.img"))?.let { return it }
        // portada local junto al archivo (best-effort, sin root)
        localFolderBytes(track)?.let { bytes ->
            val bmp = decodeScaled(bytes, 512)
            if (bmp != null) {
                saveCache(key, bytes)
                return bmp
            }
        }
        // (c) descarga en segundo plano
        val raw = fetchCoverBytes(track)
        if (raw != null && raw.isNotEmpty()) {
            if (saveCache(key, raw)) {
                return decodeScaled(raw, 512)
            }
        }
        return null
    }

    private fun embeddedBytes(track: Track): ByteArray? {
        try {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(context, track.uri)
                val pic = mmr.embeddedPicture
                if (pic != null && pic.isNotEmpty()) return pic
            } finally {
                try {
                    mmr.release()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
        return try {
            FlacTags.read(context, track.uri)?.picture
        } catch (_: Throwable) {
            null
        }
    }

    private fun localFolderBytes(track: Track): ByteArray? {
        val path = track.filePath
        if (path.isBlank()) return null
        return try {
            val f = File(path)
            val dir = f.parentFile ?: return null
            val stems = LinkedHashSet<String>()
            if (f.nameWithoutExtension.isNotBlank()) stems.add(f.nameWithoutExtension)
            val displayStem = track.displayName.substringBeforeLast('.', track.displayName).trim()
            if (displayStem.isNotEmpty()) stems.add(displayStem)
            // 1) Carátula exacta para ESTE archivo (válida incluso en carpetas compartidas).
            for (stem in stems) {
                for (ext in listOf("jpg", "jpeg", "png")) {
                    val exact = File(dir, "$stem.$ext")
                    if (exact.isFile && exact.canRead()) return exact.readBytes()
                }
            }
            // 2) Carpetas compartidas (Music/TOFF, Download, …): nunca reutilizar
            //    una imagen suelta para todas las pistas.
            if (MetadataResolver.isGenericFolderName(dir.name)) return null
            val hasSubdirs = dir.listFiles()?.any { it.isDirectory } == true
            // Solo se aceptan cover/folder en una carpeta hoja de un único álbum.
            if (hasSubdirs) return null
            val names = arrayOf(
                "cover.jpg", "cover.png", "folder.jpg", "folder.png",
                "front.jpg", "front.png", "album.jpg"
            )
            for (n in names) {
                val c = File(dir, n)
                if (c.isFile && c.canRead()) return c.readBytes()
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolvedArtistTitle(track: Track): Pair<String, String> {
        val displayBase = track.displayName.substringBeforeLast('.', track.displayName).trim()
        var title = MetadataResolver.cleanTag(track.title)
        var artist = MetadataResolver.cleanTag(track.artist)
        if (artist.isEmpty()) {
            MetadataResolver.splitArtistTitle(title)?.let { (a, t) ->
                artist = a
                title = t
            }
        }
        if (artist.isEmpty()) {
            MetadataResolver.splitArtistTitle(displayBase)?.let { (a, t) ->
                artist = a
                if (title.isEmpty() || title.equals(displayBase, ignoreCase = true)) {
                    title = t
                }
            }
        }
        if (title.isEmpty()) title = MetadataResolver.cleanTag(displayBase)
        return artist to title
    }

    private fun cacheKey(track: Track): String {
        val (artistRaw, _) = resolvedArtistTitle(track)
        val artist = artistRaw.trim().lowercase()
        val album = MetadataResolver.cleanAlbum(track.album, track.filePath).trim().lowercase()
        return if (artist.isNotEmpty() && album.isNotEmpty() &&
            !MetadataResolver.isFolderLikeAlbum(album, track.filePath)
        ) {
            Integer.toHexString("album|$artist|$album".hashCode())
        } else {
            // Falta artista o álbum real (o era el nombre de la carpeta):
            // clave por pista para no colapsar toda la biblioteca en 1.
            Integer.toHexString(track.uri.toString().hashCode())
        }
    }

    private fun saveCache(key: String, bytes: ByteArray): Boolean {
        return try {
            coversDir.mkdirs()
            val tmp = File(coversDir, "$key.tmp")
            tmp.writeBytes(bytes)
            val dst = File(coversDir, "$key.img")
            if (!tmp.renameTo(dst)) {
                dst.writeBytes(bytes)
                tmp.delete()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun decodeFile(file: File): Bitmap? {
        if (!file.isFile || !file.canRead()) return null
        return try {
            decodeScaled(file.readBytes(), 512)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeScaled(bytes: ByteArray, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            if (raw.width > maxDim || raw.height > maxDim) {
                val scale = maxDim.toFloat() / maxOf(raw.width, raw.height).toFloat()
                Bitmap.createScaledBitmap(
                    raw,
                    (raw.width * scale).toInt().coerceAtLeast(1),
                    (raw.height * scale).toInt().coerceAtLeast(1),
                    true
                ).also { if (it !== raw) raw.recycle() }
            } else raw
        } catch (_: Throwable) {
            null
        }
    }

    // ================= Fuentes de descarga (mismas que toff_ui.py) =================

    private fun fetchCoverBytes(track: Track): ByteArray? {
        val (artist, title) = resolvedArtistTitle(track)
        val album = MetadataResolver.cleanAlbum(track.album, track.filePath)
        val queries = ArrayList<Pair<String, String>>()
        if (artist.isNotEmpty() && album.isNotEmpty()) {
            queries.add("album" to "$artist $album".trim())
        }
        if (artist.isNotEmpty() && title.isNotEmpty()) {
            queries.add("track" to "$artist $title".trim())
        } else if (title.isNotEmpty()) {
            queries.add("track" to title)
        }
        if (queries.isEmpty()) return null

        // 1. Deezer API (álbum y luego canción)
        for ((ep, qTerm) in queries) {
            try {
                val q = "q=" + enc(qTerm) + "&limit=3"
                val data = httpGetJson("https://api.deezer.com/search/$ep?$q") as? JSONObject
                    ?: continue
                val arr = data.optJSONArray("data") ?: continue
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val srcObj = if (ep == "album") item else item.optJSONObject("album")
                    val imgUrl = srcObj?.optString("cover_big").orEmpty().ifBlank {
                        srcObj?.optString("cover_xl").orEmpty()
                    }.ifBlank {
                        srcObj?.optString("cover_medium").orEmpty()
                    }
                    if (imgUrl.isNotBlank()) {
                        val raw = downloadImage(imgUrl)
                        if (raw != null) return raw
                    }
                }
            } catch (_: Throwable) {
            }
        }
        // 2. iTunes Search API (respaldo álbum y canción)
        for ((ep, qTerm) in queries) {
            try {
                val ent = if (ep == "album") "album" else "song"
                val q2 = "term=" + enc(qTerm) + "&entity=$ent&limit=3"
                val data2 = httpGetJson("https://itunes.apple.com/search?$q2") as? JSONObject
                    ?: continue
                val arr = data2.optJSONArray("results") ?: continue
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val art100 = item.optString("artworkUrl100")
                    if (art100.isNotBlank()) {
                        val raw = downloadImage(art100.replace("100x100bb", "600x600bb"))
                        if (raw != null) return raw
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun httpGetJson(url: String): Any? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
            if (body.startsWith("{")) JSONObject(body) else null
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun downloadImage(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (conn.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_DOWNLOAD_BYTES) return null
                }
            }
            val raw = out.toByteArray()
            val isJpeg = raw.size >= 3 && (raw[0].toInt() and 0xFF) == 0xFF &&
                (raw[1].toInt() and 0xFF) == 0xD8 && (raw[2].toInt() and 0xFF) == 0xFF
            val isPng = raw.size >= 4 && (raw[0].toInt() and 0xFF) == 0x89 &&
                raw[1] == 'P'.code.toByte() && raw[2] == 'N'.code.toByte() &&
                raw[3] == 'G'.code.toByte()
            if (isJpeg || isPng) raw else null
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun enc(s: String): String = try {
        URLEncoder.encode(s, "UTF-8")
    } catch (_: Throwable) {
        s
    }
}
