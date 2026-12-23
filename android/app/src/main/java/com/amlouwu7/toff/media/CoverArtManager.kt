package com.amlouwu7.toff.media

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.amlouwu7.toff.library.Track
import com.amlouwu7.toff.metadata.FlacTags
import com.amlouwu7.toff.metadata.MetadataResolver
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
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
 * Las descargas se aceptan SOLO si un candidato supera la puntuación mínima de
 * coincidencia artista/álbum/título (tras normalizar); si ninguno la supera se
 * devuelve null (mejor sin carátula que una equivocada). Al cambiar
 * [CACHE_VERSION] se purgan las descargas antiguas de covers/ para que se
 * repitan con la nueva lógica; las incrustadas y las locales de carpeta no se
 * tocan.
 *
 * Los Bitmap se escalan para la tarjeta Now Playing / notificación y se
 * cachean en disco; también hay descarga en lote por álbum único.
 *
 * La caché en RAM es un [LruCache] acotado en bytes (1/16 del maxMemory,
 * entre 8 y 24 MB) para que sesiones largas no hagan crecer el heap sin
 * límite. [getInstance] comparte UNA sola instancia entre MainActivity y
 * ToffPlaybackService (antes cada uno tenía su propio mapa de Bitmap y los
 * duplicaba en RAM).
 */
class CoverArtManager private constructor(private val context: Context) {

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

        /**
         * Versión del formato de la caché de carátulas descargadas. Al subir
         * se borran únicamente los `<key>.img`/`<key>.tmp` de covers/ (las
         * erróneas ya cacheadas con la lógica vieja se vuelven a descargar);
         * las incrustadas y las de carpeta se re-extraen de su fuente, no se
         * pierden.
         */
        private const val CACHE_VERSION = 2

        /** Piso/techo de la caché de Bitmap en RAM. */
        private const val MIN_CACHE_BYTES = 8L * 1024 * 1024
        private const val MAX_CACHE_BYTES = 24L * 1024 * 1024

        @Volatile
        private var instance: CoverArtManager? = null

        /**
         * Instancia compartida (singleton) del proceso: MainActivity y
         * ToffPlaybackService usan el mismo [LruCache] y no duplican
         * Bitmaps en RAM.
         */
        fun getInstance(context: Context): CoverArtManager =
            instance ?: synchronized(CoverArtManager::class.java) {
                instance ?: CoverArtManager(context.applicationContext)
                    .also { instance = it }
            }

        /** ~16 MB objetivo: 1/16 del maxMemory, acotado entre 8 y 24 MB. */
        private fun computeCacheBytes(): Int {
            val maxHeap = Runtime.getRuntime().maxMemory()
            val bytes = if (maxHeap > 0L) maxHeap / 16L else MIN_CACHE_BYTES
            return bytes.coerceIn(MIN_CACHE_BYTES, MAX_CACHE_BYTES).toInt()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "ToffCovers").apply { isDaemon = true }
    }

    /**
     * Caché LRU de Bitmaps medida en bytes reales ([Bitmap.getAllocationByteCount]).
     * Los Bitmaps expulsados NO se reciclan aquí: una vista (ImageView de la
     * tarjeta / notificación) puede seguir teniéndolos; al quedar sin
     * referencias el GC los libera.
     */
    private val cache = object : LruCache<String, Bitmap>(computeCacheBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    private val missing = ConcurrentHashMap.newKeySet<String>()
    private val pending = ConcurrentHashMap<String, CopyOnWriteArrayList<(Track, Bitmap?) -> Unit>>()
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val lock = Any()

    @Volatile var batchState: BatchState = BatchState()
        private set
    private var batchListener: ((BatchState) -> Unit)? = null

    private val coversDir: File by lazy {
        File(context.filesDir, "covers").apply {
            mkdirs()
            purgeStaleCache()
        }
    }

    /**
     * Borra SOLO las carátulas descargadas de covers/ cuando la versión de la
     * caché es anterior a [CACHE_VERSION] (marcador `.cache_version`). Así las
     * carátulas incorrectas ya guardadas con la lógica vieja se vuelven a
     * descargar con la nueva validación; las incrustadas y las locales de
     * carpeta no se tocan (se re-extraen de su fuente al hacer falta).
     */
    private fun File.purgeStaleCache() {
        try {
            val marker = File(this, ".cache_version")
            val current = try {
                marker.readText().trim()
            } catch (_: Throwable) {
                ""
            }
            if (current == CACHE_VERSION.toString()) return
            listFiles()?.forEach { f ->
                if (f.isFile && (f.name.endsWith(".img") || f.name.endsWith(".tmp"))) {
                    f.delete()
                }
            }
            marker.writeText(CACHE_VERSION.toString())
        } catch (_: Throwable) {
        }
    }

    fun cached(track: Track): Bitmap? = cache.get(cacheKey(track))

    fun invalidate(track: Track) {
        val key = cacheKey(track)
        cache.remove(key)
        missing.remove(key)
    }

    /**
     * Libera RAM bajo presión de memoria (conectado a onTrimMemory() de
     * MainActivity y ToffPlaybackService). En segundo plano se vacía por
     * completo; en primer plano solo se recorta parcialmente.
     */
    fun trimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> cache.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ->
                cache.trimToSize(cache.maxSize() / 2)
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ->
                cache.trimToSize((cache.maxSize() * 3) / 4)
        }
    }

    fun load(track: Track, force: Boolean = false, callback: (Track, Bitmap?) -> Unit) {
        val key = cacheKey(track)
        if (!force) {
            cache.get(key)?.let { bmp ->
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
                cache.put(key, bmp)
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
                                missing.remove(key)
                                ok++
                                // RAM: las carátulas del lote SOLO se guardan
                                // en disco (filesDir/covers); no se cargan al
                                // LruCache (evita llenarlo con cientos de
                                // Bitmaps). Sólo se decodifica y notifica si
                                // hay un callback pendiente para esta clave.
                                if (pending.containsKey(key)) {
                                    val bmp = decodeScaled(bytes, 512)
                                    if (bmp != null) {
                                        cache.put(key, bmp)
                                        invalidatePending(key, tr, bmp)
                                    }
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
        if (cache.get(key) != null) return true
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

    /** Candidato de carátula: puntuación de coincidencia + URL de la imagen. */
    private data class Candidate(val score: Int, val url: String)

    /** Puntuación mínima para aceptar un candidato (mejor null que errónea). */
    private val MIN_SCORE = 4

    private val STOPWORDS = setOf(
        "the", "a", "an", "de", "del", "la", "las", "los", "el", "un", "una",
        "y", "e", "o", "u", "en", "con", "para", "por", "sin", "of", "and",
        "or", "from", "to", "in", "on", "at", "da", "di", "von"
    )

    /** Contenido entre corchetes: siempre ruido de edición. */
    private val BRACKET_BLOCK = Regex("\\[[^]]*]")

    /** Paréntesis con créditos/edición: (feat. …), (deluxe), (remastered)… */
    private val EDITION_BLOCK = Regex("\\([^)]*\\)")
    private val EDITION_WORDS = Regex(
        "\\b(feat|featuring|ft|con|with|vs|deluxe|remaster|remastered|edition|" +
            "explicit|version|mono|stereo|anniversary|bonus|limited|expanded|ep|single)\\b"
    )

    /** Sufijos con guion al final: "- ep", "- single", "- remastered"… */
    private val TRAILING_SUFFIX = Regex(
        "\\s+[-–—:]\\s*\\b(ep|single|deluxe(?:\\s+edition)?|remaster(?:ed)?|" +
            "explicit|version|mono|stereo|anniversary|edition)\\b.*$",
        RegexOption.IGNORE_CASE
    )

    private val NON_ALNUM = Regex("[^a-z0-9]+")
    private val MARKS = Regex("\\p{M}+")

    /**
     * Normaliza texto de artista/álbum/título para comparar: minúsculas, sin
     * acentos/diacríticos (NFD + quitar \\p{M}), sin corchetes, sin paréntesis
     * de edición/créditos ((feat. …), (deluxe), (remastered)…), sin sufijos
     * "- ep"/"- single"… y sólo letras/números/espacios.
     */
    private fun normalize(s: String): String {
        var out = s.lowercase()
        out = Normalizer.normalize(out, Normalizer.Form.NFD)
        out = MARKS.replace(out, "")
        out = BRACKET_BLOCK.replace(out, " ")
        out = EDITION_BLOCK.replace(out) { m ->
            if (EDITION_WORDS.containsMatchIn(m.value)) " " else m.value
        }
        out = TRAILING_SUFFIX.replace(out, " ")
        return NON_ALNUM.replace(out, " ").trim()
    }

    /** Tokens significativos (sin stopwords ni letras sueltas). */
    private fun tokens(normalized: String): Set<String> =
        normalized.split(' ').filter { it.length > 1 && it !in STOPWORDS }.toSet()

    /**
     * Coincidencia textual: igualdad normalizada o solape fuerte de tokens
     * (contención en algún sentido, p. ej. "The X" vs "X", "Sirano & Sirino"
     * vs "Sirano e Sirino").
     */
    private fun textMatches(q: String, r: String): Boolean {
        val nq = normalize(q)
        val nr = normalize(r)
        if (nq.isEmpty() || nr.isEmpty()) return false
        if (nq == nr) return true
        val tq = tokens(nq)
        val tr = tokens(nr)
        if (tq.isEmpty() || tr.isEmpty()) return false
        return tq == tr || tr.containsAll(tq) || tq.containsAll(tr)
    }

    /** Puntos de coincidencia: 3 si es idéntico normalizado, 2 si por tokens. */
    private fun matchPoints(q: String, r: String): Int =
        if (normalize(q) == normalize(r)) 3 else 2

    /**
     * Detecta resultados INVERTIDOS (artist="Frontera"/title="Lentamente"
     * cuando buscamos artist="Lentamente"/title="Frontera"): nunca aceptar.
     */
    private fun looksSwapped(qArtist: String, qTitle: String, rArtist: String, rTitle: String): Boolean {
        if (qArtist.isBlank() || qTitle.isBlank()) return false
        return textMatches(qArtist, rTitle) && textMatches(qTitle, rArtist)
    }

    private fun isVariousArtists(s: String): Boolean {
        val n = normalize(s)
        return n == "va" || n == "v a" || n == "various" || n == "varios" ||
            n == "varie" || n == "varia" ||
            n.contains("various artists") || n.contains("varios artistas")
    }

    /**
     * Búsqueda de ÁLBUM: exige coincidencia de artista y de álbum.
     * Devuelve -1 si se rechaza.
     */
    private fun scoreAlbumCandidate(
        qArtist: String, qAlbum: String, rArtist: String, rAlbum: String
    ): Int {
        if (qArtist.isBlank() || qAlbum.isBlank()) return -1
        if (!textMatches(qArtist, rArtist)) return -1
        if (!textMatches(qAlbum, rAlbum)) return -1
        return matchPoints(qArtist, rArtist) + matchPoints(qAlbum, rAlbum)
    }

    /**
     * Búsqueda de TÍTULO/canción: exige coincidencia de artista y de título
     * (puntos extra si además coincide el álbum). "Various Artists" sólo se
     * acepta con álbum + título coincidentes. Devuelve -1 si se rechaza.
     */
    private fun scoreTrackCandidate(
        qArtist: String, qTitle: String, qAlbum: String,
        rArtist: String, rTitle: String, rAlbum: String
    ): Int {
        if (qArtist.isBlank() || qTitle.isBlank()) return -1
        if (looksSwapped(qArtist, qTitle, rArtist, rTitle)) return -1
        val va = isVariousArtists(rArtist)
        if (va) {
            // Compilación: sólo con álbum Y título coincidentes.
            if (!textMatches(qAlbum, rAlbum) || !textMatches(qTitle, rTitle)) return -1
        } else {
            if (!textMatches(qArtist, rArtist)) return -1
            if (!textMatches(qTitle, rTitle)) return -1
        }
        var score = if (va) 1 else matchPoints(qArtist, rArtist)
        score += matchPoints(qTitle, rTitle)
        if (textMatches(qAlbum, rAlbum)) score += matchPoints(qAlbum, rAlbum)
        return score
    }

    /**
     * Reúne candidatos de Deezer (consulta estructurada y libre, álbum y
     * canción) e iTunes (respaldo), los puntúa/valida y descarga el de MAYOR
     * puntuación que supere [MIN_SCORE]. Si ninguno la supera, null.
     */
    private fun fetchCoverBytes(track: Track): ByteArray? {
        val (artist, title) = resolvedArtistTitle(track)
        val qArtist = artist.trim()
        val qTitle = title.trim()
        val qAlbum = MetadataResolver.cleanAlbum(track.album, track.filePath).trim()
        // Sin artista no hay nada que validar: mejor sin carátula que errónea.
        if (qArtist.isEmpty()) return null

        val candidates = ArrayList<Candidate>()
        // 1. Deezer: estructurada primero, luego búsqueda libre.
        if (qAlbum.isNotEmpty()) {
            candidates += deezerCandidates("album", "artist:\"$qArtist\" album:\"$qAlbum\"", true, qArtist, qAlbum, qTitle)
            candidates += deezerCandidates("album", "$qArtist $qAlbum", true, qArtist, qAlbum, qTitle)
        }
        if (qTitle.isNotEmpty()) {
            candidates += deezerCandidates("track", "artist:\"$qArtist\" track:\"$qTitle\"", false, qArtist, qAlbum, qTitle)
            candidates += deezerCandidates("track", "$qArtist $qTitle", false, qArtist, qAlbum, qTitle)
        }
        // 2. iTunes Search API (respaldo álbum y canción).
        if (qAlbum.isNotEmpty()) {
            candidates += itunesCandidates("album", qArtist, qAlbum, qTitle)
        }
        if (qTitle.isNotEmpty()) {
            candidates += itunesCandidates("song", qArtist, qAlbum, qTitle)
        }
        if (candidates.isEmpty()) return null

        val best = candidates.filter { it.score >= MIN_SCORE }.sortedByDescending { it.score }
        for (c in best) {
            val raw = downloadImage(c.url)
            if (raw != null && raw.isNotEmpty()) return raw
        }
        return null
    }

    /** Consulta Deezer (endpoint album o track) y puntuación de sus resultados. */
    private fun deezerCandidates(
        ep: String, rawQuery: String, isAlbum: Boolean,
        qArtist: String, qAlbum: String, qTitle: String
    ): List<Candidate> {
        val out = ArrayList<Candidate>()
        try {
            val data = httpGetJson(
                "https://api.deezer.com/search/$ep?q=" + enc(rawQuery) + "&limit=10"
            ) as? JSONObject ?: return out
            val arr = data.optJSONArray("data") ?: return out
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val rArtist = item.optJSONObject("artist")?.optString("name").orEmpty()
                val rName = item.optString("title")
                val rAlbum: String
                val cover: String
                if (isAlbum) {
                    rAlbum = rName
                    cover = deezerCover(item)
                } else {
                    val alb = item.optJSONObject("album") ?: continue
                    rAlbum = alb.optString("title")
                    cover = deezerCover(alb)
                }
                if (cover.isBlank()) continue
                val score = if (isAlbum) {
                    scoreAlbumCandidate(qArtist, qAlbum, rArtist, rAlbum)
                } else {
                    scoreTrackCandidate(qArtist, qTitle, qAlbum, rArtist, rName, rAlbum)
                }
                if (score > 0) out += Candidate(score, cover)
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun deezerCover(o: JSONObject): String =
        o.optString("cover_big").orEmpty().ifBlank {
            o.optString("cover_xl").orEmpty()
        }.ifBlank {
            o.optString("cover_medium").orEmpty()
        }

    /** Consulta iTunes Search (entity album o song) y puntuación de resultados. */
    private fun itunesCandidates(
        entity: String, qArtist: String, qAlbum: String, qTitle: String
    ): List<Candidate> {
        val out = ArrayList<Candidate>()
        try {
            val term = if (entity == "album") "$qArtist $qAlbum".trim() else "$qArtist $qTitle".trim()
            if (term.isEmpty()) return out
            val data = httpGetJson(
                "https://itunes.apple.com/search?term=" + enc(term) +
                    "&entity=$entity&limit=10"
            ) as? JSONObject ?: return out
            val arr = data.optJSONArray("results") ?: return out
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val art = item.optString("artworkUrl100")
                if (art.isBlank()) continue
                val rArtist = item.optString("artistName")
                val rAlbum = item.optString("collectionName")
                val score = if (entity == "album") {
                    scoreAlbumCandidate(qArtist, qAlbum, rArtist, rAlbum)
                } else {
                    scoreTrackCandidate(qArtist, qTitle, qAlbum, rArtist, item.optString("trackName"), rAlbum)
                }
                if (score > 0) out += Candidate(score, art.replace("100x100bb", "600x600bb"))
            }
        } catch (_: Throwable) {
        }
        return out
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
