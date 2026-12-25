package com.amlouwu7.toff.media

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import com.amlouwu7.toff.library.Track
import com.amlouwu7.toff.metadata.FlacTags
import com.amlouwu7.toff.metadata.MetadataResolver
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.text.Regex

/**
 * Letras sincronizadas nativo:
 *
 * Orden de búsqueda:
 *  a) archivo .lrc/.txt local junto a la pista (si la ruta es accesible),
 *  b) caché local en filesDir/lyrics/,
 *  c) tags Vorbis incrustados en FLAC (LYRICS / UNSYNCEDLYRICS / SYNCEDLYRICS),
 *  d) descarga en segundo plano desde LRCLIB (/api/get y fallback /api/search).
 *
 * El resultado se cachea como .lrc en filesDir/lyrics/ y el parser LRC admite
 * varias marcas de tiempo por línea y búsqueda de línea activa por positionMs.
 */
class LyricsManager(private val context: Context) {

    enum class Status { LOADING, READY, NONE }
    enum class Mode { SYNCED, PLAIN }

    data class LyricLine(val timeMs: Long, val text: String)

    data class Lyrics(
        val status: Status,
        val mode: Mode = Mode.PLAIN,
        val lines: List<LyricLine> = emptyList(),
        val source: String = ""
    )

    data class BatchState(
        val running: Boolean = false,
        val cancelRequested: Boolean = false,
        val done: Int = 0,
        val total: Int = 0,
        val ok: Int = 0,
        val skip: Int = 0,
        val errors: Int = 0,
        val notFound: Int = 0,
        val diagnostics: String = "",
        val message: String = ""
    )

    private enum class RemoteOutcome { NONE, OK, NOT_FOUND, HTTP_ERROR, SKIPPED }

    private data class FetchResult(
        val raw: String,
        val outcome: RemoteOutcome,
        val detail: String = ""
    )

    private data class LoadResult(
        val lyrics: Lyrics,
        val outcome: RemoteOutcome,
        val detail: String = ""
    )

    private data class HttpJson(
        val body: Any?,
        val status: Int,
        val error: String? = null,
        /** Cabecera Retry-After (segundos) presente en un 429. */
        val retryAfterSec: Int? = null,
        /** Excepción de red transitoria (timeout/IO) → reintento con backoff. */
        val transientNetwork: Boolean = false
    ) {
        val ok: Boolean get() = status in 200..299 && error == null
    }

    companion object {
        private const val TAG = "LyricsManager"
        private const val USER_AGENT = "TOFF/1.1-preview (https://github.com/PonyoHams/TOFF)"

        /** Máximo de intentos HTTP por petición (inicial + 2 reintentos). */
        private const val MAX_HTTP_ATTEMPTS = 3
        private val TS_REGEX = Regex("\\[(\\d{1,3}):(\\d{1,2}(?:\\.\\d{1,3})?)\\]")
        private val META_REGEX = Regex("^\\[[A-Za-z]+:[^\\]]*\\]$")

        fun parseLrc(raw: String): Lyrics {
            val synced = ArrayList<LyricLine>()
            val plain = ArrayList<LyricLine>()
            for ((idx, line) in raw.lineSequence().withIndex()) {
                val matches = TS_REGEX.findAll(line).toList()
                if (matches.isNotEmpty()) {
                    val text = TS_REGEX.replace(line, "").trim().ifEmpty { "♪" }
                    for (m in matches) {
                        val min = m.groupValues[1].toLongOrNull() ?: 0L
                        val sec = m.groupValues[2].toDoubleOrNull() ?: 0.0
                        synced.add(LyricLine((min * 60_000L) + (sec * 1000.0).toLong(), text))
                    }
                } else {
                    val t = line.trim()
                    if (t.isNotEmpty() && !META_REGEX.matches(t)) {
                        plain.add(LyricLine(idx.toLong(), t))
                    }
                }
            }
            if (synced.isNotEmpty()) {
                synced.sortBy { it.timeMs }
                return Lyrics(Status.READY, Mode.SYNCED, synced)
            }
            return Lyrics(Status.READY, Mode.PLAIN, plain)
        }

        /** Índice de la línea activa, aplicando el [offsetMs] de desfase del usuario. */
        fun activeIndex(lyrics: Lyrics, positionMs: Long, offsetMs: Long = 0): Int {
            if (lyrics.mode != Mode.SYNCED || lyrics.lines.isEmpty()) return -1
            val target = positionMs + offsetMs + 250L
            var lo = 0
            var hi = lyrics.lines.size - 1
            var ans = -1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (lyrics.lines[mid].timeMs <= target) {
                    ans = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            return ans
        }

        private fun encode(s: String): String = try {
            URLEncoder.encode(s, "UTF-8")
        } catch (_: Throwable) {
            s
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ToffLyrics").apply { isDaemon = true }
    }

    /** Caché en RAM acotada a 64 entradas (LRU); el resto vive en disco. */
    private val cache = object : LruCache<String, Lyrics>(64) {}

    private val pending = ConcurrentHashMap<String, CopyOnWriteArrayList<(Track, Lyrics) -> Unit>>()
    private val lock = Any()

    /** Desfase de letras persistido por pista (clave segura para SharedPreferences). */
    private val prefs by lazy { context.getSharedPreferences("toff_lyrics_offset", Context.MODE_PRIVATE) }
    private fun offsetKey(uri: String) = "off_" + uri.replace(Regex("[^a-zA-Z0-9]"), "_")
    fun lyricsOffsetMs(uri: String): Long = prefs.getLong(offsetKey(uri), 0)
    fun setLyricsOffsetMs(uri: String, ms: Long) { prefs.edit().putLong(offsetKey(uri), ms).apply() }

    @Volatile var batchState: BatchState = BatchState()
        private set
    private var batchListener: ((BatchState) -> Unit)? = null

    private val lyricsDir: File by lazy {
        File(context.filesDir, "lyrics").apply { mkdirs() }
    }

    fun cached(track: Track): Lyrics? = cache.get(track.uri.toString())
    fun cachedByUri(uri: String): Lyrics? = cache.get(uri)

    fun load(track: Track, force: Boolean = false, callback: (Track, Lyrics) -> Unit) {
        val key = track.uri.toString()
        if (!force) {
            val hit = cache.get(key)
            if (hit != null && hit.status != Status.LOADING) {
                mainHandler.post { callback(track, hit) }
                return
            }
        }
        val shouldStart: Boolean
        synchronized(lock) {
            var list = pending[key]
            if (list == null) {
                list = CopyOnWriteArrayList()
                pending[key] = list
            }
            list.add(callback)
            val existing = cache.get(key)
            if (existing == null || force) {
                cache.put(key, Lyrics(Status.LOADING))
                shouldStart = true
            } else {
                shouldStart = false
            }
        }
        if (shouldStart) {
            executor.execute {
                val result = loadSyncDetailed(track, allowRemote = true)
                val lyrics = result.lyrics
                cache.put(key, lyrics)
                val callbacks = pending.remove(key)
                callbacks?.forEach { cb ->
                    mainHandler.post { cb(track, lyrics) }
                }
            }
        }
    }

    /** Descarga en lote para toda la biblioteca; si ya corre, cancela. */
    fun toggleBatch(tracks: List<Track>, listener: (BatchState) -> Unit): Boolean {
        if (batchState.running) {
            batchState = batchState.copy(cancelRequested = true, message = "Cancelando…")
            publishBatch()
            return false
        }
        val snapshot = ArrayList(tracks)
        if (snapshot.isEmpty()) {
            batchState = BatchState(message = "Sin canciones en la biblioteca")
            mainHandler.post { listener(batchState) }
            return false
        }
        batchListener = listener
        batchState = BatchState(
            running = true, total = snapshot.size, message = "Descargando letras: 0/${snapshot.size}"
        )
        publishBatch()
        executor.execute {
            var ok = 0
            var skip = 0
            var errors = 0
            var notFound = 0
            var done = 0
            var errorDetail = ""
            var notFoundDetail = ""
            try {
                for ((idx, tr) in snapshot.withIndex()) {
                    if (batchState.cancelRequested) break
                    if (hasLocalOrEmbedded(tr)) {
                        skip++
                    } else {
                        val key = tr.uri.toString()
                        val res = loadSyncDetailed(tr, allowRemote = true)
                        if (res.lyrics.status == Status.READY) {
                            cache.put(key, res.lyrics)
                            ok++
                        } else {
                            val label = MetadataResolver.cleanTag(tr.title)
                                .ifEmpty { tr.displayName.ifBlank { tr.uri.toString() } }
                            when (res.outcome) {
                                RemoteOutcome.HTTP_ERROR -> {
                                    errors++
                                    if (errorDetail.isEmpty()) {
                                        errorDetail = "$label: ${res.detail.ifBlank { "error HTTP" }}"
                                    }
                                }
                                RemoteOutcome.NOT_FOUND, RemoteOutcome.SKIPPED -> {
                                    notFound++
                                    if (notFoundDetail.isEmpty()) {
                                        notFoundDetail = "$label: ${res.detail.ifBlank { "no encontrada" }}"
                                    }
                                }
                                else -> {}
                            }
                        }
                    }
                    done = idx + 1
                    val errSuffix = if (errors > 0) ", $errors err HTTP" else ""
                    batchState = batchState.copy(
                        done = done, ok = ok, skip = skip,
                        errors = errors, notFound = notFound,
                        diagnostics = errorDetail.ifEmpty { notFoundDetail },
                        message = "Descargando letras: $done/${snapshot.size} ($ok ok$errSuffix)"
                    )
                    publishBatch()
                    // Espaciado mínimo entre pistas: evita 429/5xx de LRCLIB
                    // en lotes grandes (antes 100 ms).
                    try {
                        Thread.sleep(350)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } finally {
                val canceled = batchState.cancelRequested
                val prefix = if (canceled) "Cancelado" else "Listo"
                val diagnostics = errorDetail.ifEmpty { notFoundDetail }
                val detailSuffix = if (diagnostics.isNotEmpty()) {
                    " · ${diagnostics.take(120)}"
                } else ""
                val message =
                    "$prefix: $ok letras descargadas, $skip ya locales, " +
                    "$errors errores HTTP, $notFound no encontradas " +
                    "($done/${snapshot.size})$detailSuffix"
                Log.i(TAG, message)
                batchState = batchState.copy(
                    running = false,
                    cancelRequested = false,
                    done = done, ok = ok, skip = skip,
                    errors = errors, notFound = notFound,
                    diagnostics = diagnostics,
                    message = message
                )
                publishBatch()
            }
        }
        return true
    }

    private fun publishBatch() {
        val state = batchState
        val cb = batchListener ?: return
        mainHandler.post { cb(state) }
    }

    private fun hasLocalOrEmbedded(track: Track): Boolean {
        if (findLocalFile(track) != null) return true
        if (findCacheFile(track) != null) return true
        return embeddedLyrics(track).isNotEmpty()
    }

    private fun loadSyncDetailed(track: Track, allowRemote: Boolean): LoadResult {
        // CLAVE DE DISCO: hash hex de cacheKey(track), la misma que usa
        // findCacheFile(). Antes se guardaba con track.uri.toString() y los
        // .lrc nunca se encontraban en filesDir/lyrics/ (fallo de caché).
        val key = cacheKey(track)
        // (a) archivo local junto a la pista
        findLocalFile(track)?.let { f ->
            try {
                val lyr = parseLrc(f.readText(Charsets.UTF_8)).copy(source = "archivo local")
                return LoadResult(lyr, RemoteOutcome.NONE)
            } catch (_: Throwable) {
            }
        }
        // (b) caché local
        findCacheFile(track)?.let { f ->
            try {
                return LoadResult(
                    parseLrc(f.readText(Charsets.UTF_8)).copy(source = "caché local"),
                    RemoteOutcome.NONE
                )
            } catch (_: Throwable) {
            }
        }
        // (c) tags Vorbis incrustados en FLAC
        val emb = embeddedLyrics(track)
        if (emb.isNotEmpty()) {
            val lyr = parseLrc(emb).copy(source = "FLAC incrustado")
            writeCache(key, emb)
            return LoadResult(lyr, RemoteOutcome.NONE)
        }
        // (d) LRCLIB en segundo plano
        if (allowRemote) {
            val fetched = fetchLrclibDetailed(track)
            if (fetched.raw.isNotEmpty()) {
                writeCache(key, fetched.raw)
                return LoadResult(
                    parseLrc(fetched.raw).copy(source = "LRCLIB"),
                    RemoteOutcome.OK,
                    fetched.detail
                )
            }
            return LoadResult(Lyrics(Status.NONE), fetched.outcome, fetched.detail)
        }
        return LoadResult(Lyrics(Status.NONE), RemoteOutcome.NONE)
    }

    private fun embeddedLyrics(track: Track): String {
        return try {
            val info = FlacTags.read(context, track.uri) ?: return ""
            info.comment("LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS")
        } catch (_: Throwable) {
            ""
        }
    }

    private fun findLocalFile(track: Track): File? {
        val path = track.filePath
        if (path.isBlank()) return null
        return try {
            val f = File(path)
            val base = f.parentFile?.resolve(f.nameWithoutExtension) ?: return null
            listOf(File(base.path + ".lrc"), File(base.path + ".txt")).firstOrNull {
                it.isFile && it.canRead()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun findCacheFile(track: Track): File? {
        val key = cacheKey(track)
        return listOf(File(lyricsDir, "$key.lrc"), File(lyricsDir, "$key.txt"))
            .firstOrNull { it.isFile && it.canRead() }
    }

    private fun writeCache(key: String, raw: String) {
        try {
            lyricsDir.mkdirs()
            val tmp = File(lyricsDir, "$key.lrc.tmp")
            tmp.writeText(raw, Charsets.UTF_8)
            val dst = File(lyricsDir, "$key.lrc")
            if (!tmp.renameTo(dst)) {
                dst.writeText(raw, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    private fun cacheKey(track: Track): String =
        Integer.toHexString(track.uri.toString().hashCode())

    /** Resuelve artista/título limpios, con fallback "Artista - Título". */
    private fun resolveSong(track: Track): Pair<String, String> {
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

    private fun pickLyrics(obj: JSONObject?): String {
        return (obj?.optString("syncedLyrics").orEmpty().ifBlank {
            obj?.optString("plainLyrics").orEmpty()
        }).trim()
    }

    private fun fetchLrclibDetailed(track: Track): FetchResult {
        val (artist, title) = resolveSong(track)
        if (title.isEmpty()) {
            return FetchResult("", RemoteOutcome.SKIPPED, "sin título/artista resolubles")
        }
        val album = MetadataResolver.cleanAlbum(track.album, track.filePath)
        val dur = (track.durationMs / 1000L).coerceAtLeast(0L)
        val notes = ArrayList<String>()
        var sawHttpError = false
        var sawNotFound = false

        fun httpNote(label: String, res: HttpJson): String {
            val status = if (res.status > 0) "HTTP ${res.status}" else "red"
            val err = res.error?.takeIf { res.status == 0 || !it.startsWith("HTTP ") }
            return "$label=$status${if (err != null) "($err)" else ""}"
        }

        if (artist.isNotEmpty()) {
            // 1) /api/get con metadatos exactos
            val q = buildString {
                append("artist_name=").append(encode(artist))
                append("&track_name=").append(encode(title))
                if (album.isNotEmpty()) append("&album_name=").append(encode(album))
                if (dur > 0L) append("&duration=").append(dur)
            }
            val getRes = httpGetJsonResult("https://lrclib.net/api/get?$q")
            if (getRes.ok) {
                val data = getRes.body as? JSONObject
                if (data != null) {
                    val raw = pickLyrics(data)
                    if (raw.isNotEmpty()) return FetchResult(raw, RemoteOutcome.OK, "get OK")
                    sawNotFound = true
                    notes.add("get=vacío")
                } else {
                    sawHttpError = true
                    notes.add("get=respuesta inesperada")
                }
            } else if (getRes.status == 404) {
                sawNotFound = true
                notes.add("get=404")
            } else {
                sawHttpError = true
                notes.add(httpNote("get", getRes))
            }

            // 2) /api/search por artista + título (fallback: pausa breve para
            // no encadenar peticiones y provocar 429).
            sleepQuietly(150)
            val q2 = "artist_name=" + encode(artist) + "&track_name=" + encode(title)
            val searchRes = searchLrclib("https://lrclib.net/api/search?$q2", "search")
            if (searchRes.raw.isNotEmpty()) {
                return FetchResult(searchRes.raw, RemoteOutcome.OK, searchRes.note)
            }
            if (searchRes.httpError) sawHttpError = true
            if (searchRes.notFound) sawNotFound = true
            if (searchRes.note.isNotEmpty()) notes.add(searchRes.note)
        } else {
            // Sin artista: /api/search?q=título
            val q3 = "q=" + encode(title)
            val searchRes = searchLrclib("https://lrclib.net/api/search?$q3", "search(q)")
            if (searchRes.raw.isNotEmpty()) {
                return FetchResult(searchRes.raw, RemoteOutcome.OK, searchRes.note)
            }
            if (searchRes.httpError) sawHttpError = true
            if (searchRes.notFound) sawNotFound = true
            if (searchRes.note.isNotEmpty()) notes.add(searchRes.note)
        }

        val detail = notes.joinToString("; ").take(160).ifEmpty { "sin resultados" }
        // Una ausencia DEFINITIVA (get=404 o search=0 resultados) es NOT_FOUND
        // aunque otro endpoint haya tenido un error HTTP transitorio.
        // HTTP_ERROR sólo cuando no hubo respuesta definitiva y el error de
        // red/HTTP persistió tras los reintentos.
        val outcome = when {
            sawNotFound -> RemoteOutcome.NOT_FOUND
            sawHttpError -> RemoteOutcome.HTTP_ERROR
            else -> RemoteOutcome.NOT_FOUND
        }
        val label = if (artist.isNotEmpty()) "$artist - $title" else title
        return FetchResult("", outcome, "$label → $detail")
    }

    private data class SearchOutcome(
        val raw: String = "",
        val httpError: Boolean = false,
        val notFound: Boolean = false,
        val note: String = ""
    )

    private fun searchLrclib(url: String, label: String): SearchOutcome {
        val res = httpGetJsonResult(url)
        if (!res.ok) {
            if (res.status == 404) {
                return SearchOutcome(notFound = true, note = "$label=404")
            }
            val status = if (res.status > 0) "HTTP ${res.status}" else "red"
            val err = res.error?.takeIf { res.status == 0 || !it.startsWith("HTTP ") }
            return SearchOutcome(
                httpError = true,
                note = "$label=$status${if (err != null) "($err)" else ""}"
            )
        }
        val arr = res.body as? JSONArray
            ?: return SearchOutcome(httpError = true, note = "$label=respuesta inesperada")
        if (arr.length() == 0) return SearchOutcome(notFound = true, note = "$label=0")
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val raw = pickLyrics(item)
            if (raw.isNotEmpty()) return SearchOutcome(raw = raw, note = "$label OK")
        }
        return SearchOutcome(notFound = true, note = "$label=sin letra")
    }

    /**
     * GET JSON con reintentos y backoff exponencial (máx. [MAX_HTTP_ATTEMPTS]
     * intentos) para HTTP 429 (respetando Retry-After), 502/503/504 y
     * timeouts/fallos transitorios de red.
     */
    private fun httpGetJsonResult(url: String): HttpJson {
        var attempt = 0
        while (true) {
            attempt++
            val last = httpGetJsonOnce(url)
            if (last.ok) return last
            val retryable = last.status == 429 || last.status == 502 ||
                last.status == 503 || last.status == 504 || last.transientNetwork
            if (!retryable || attempt >= MAX_HTTP_ATTEMPTS) return last
            val waitMs = retryDelayMs(last.status, last.retryAfterSec, attempt)
            Log.i(TAG, "httpGetJson: HTTP ${last.status} — reintento $attempt/$MAX_HTTP_ATTEMPTS en ${waitMs} ms")
            if (!sleepQuietly(waitMs)) return last
        }
    }

    /**
     * Un único intento. En no-2xx lee y cierra [HttpURLConnection.getErrorStream]
     * para incluir el motivo REAL del servidor en el diagnóstico, y captura
     * Retry-After (segundos) para el backoff del 429.
     */
    private fun httpGetJsonOnce(url: String): HttpJson {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val reason = try {
                    conn.errorStream?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText().trim() }.orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                val retryAfter = conn.getHeaderField("Retry-After")?.trim()
                    ?.toIntOrNull()?.coerceIn(0, 300)
                val err = if (reason.isNotEmpty()) "HTTP $code: ${reason.take(120)}"
                else "HTTP $code"
                HttpJson(null, code, err, retryAfterSec = retryAfter)
            } else {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val trimmed = body.trim()
                val parsed: Any? = when {
                    trimmed.startsWith("[") -> try { JSONArray(trimmed) } catch (_: Throwable) { null }
                    trimmed.startsWith("{") -> try { JSONObject(trimmed) } catch (_: Throwable) { null }
                    else -> null
                }
                if (parsed == null) {
                    HttpJson(null, code, "respuesta no JSON")
                } else {
                    HttpJson(parsed, code, null)
                }
            }
        } catch (t: Throwable) {
            val transient = t is SocketTimeoutException || t is IOException ||
                t is ConnectException
            HttpJson(
                null, 0, "${t.javaClass.simpleName}: ${t.message ?: "red"}",
                transientNetwork = transient
            )
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Backoff exponencial (1 s, 2 s, 4 s…); en 429 se respeeta Retry-After
     * (acotado a 30 s) si viene en segundos.
     */
    private fun retryDelayMs(status: Int, retryAfterSec: Int?, attempt: Int): Long {
        if (status == 429 && retryAfterSec != null && retryAfterSec > 0) {
            return (retryAfterSec * 1000L).coerceIn(1000L, 30_000L)
        }
        return 1000L shl (attempt - 1).coerceIn(0, 3)
    }

    /** @return true si durmió completo; false si fue interrumpido. */
    private fun sleepQuietly(ms: Long): Boolean = try {
        Thread.sleep(ms)
        true
    } catch (_: InterruptedException) {
        false
    }
}
