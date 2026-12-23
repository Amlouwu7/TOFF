package com.amlouwu7.toff.tidal

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.util.Xml
import com.amlouwu7.toff.library.MediaStoreAudioWriter
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * Guard global de descargas TIDAL: impide dos lotes/descargas exclusivas en
 * paralelo y reserva atómicamente claves (trackId + nombre de archivo) para
 * que la misma pista nunca se descargue dos veces, aunque se recree la UI.
 */
internal object TidalDownloadGuard {
    private val exclusiveBusy = AtomicBoolean(false)
    private val lock = Any()
    private val activeKeys = HashSet<String>()

    fun beginExclusive(): Boolean = exclusiveBusy.compareAndSet(false, true)

    fun endExclusive() {
        exclusiveBusy.set(false)
    }

    fun keysFor(trackId: Long, fileName: String): List<String> = listOf(
        "id:$trackId",
        "name:${MediaStoreAudioWriter.normalizeName(fileName)}"
    )

    fun tryReserve(keys: Collection<String>): Boolean = synchronized(lock) {
        if (keys.any { it in activeKeys }) return@synchronized false
        activeKeys.addAll(keys)
        true
    }

    fun release(keys: Collection<String>) {
        synchronized(lock) {
            activeKeys.removeAll(keys.toSet())
        }
    }
}

/**
 * Descarga TIDAL en Kotlin nativo — REGLA DURA: SOLO .flac reales.
 *
 * El downloader NUNCA guarda .m4a/.mp4. Todo audio se produce en un temporal
 * de cacheDir y se valida que empiece por los magic bytes "fLaC"
 * (0x66 0x4C 0x61 0x43) antes de tocar Music/TOFF. Si no es FLAC, se borra el
 * temporal y se intenta el siguiente paso; si nada produce FLAC, se busca una
 * ALTERNATIVA en TIDAL y, si tampoco hay, se omite sin escribir nada.
 *
 * Cascada FLAC-only por track (TidalParsers.flacCascadeFor):
 *  - Paso 1 (MAX): HI_RES_LOSSLESS. BTS con FLAC real (fLaC) → guarda .flac.
 *    BTS/DASH con fMP4 (ftyp) y códec flac/vacío → remux a .flac nativo
 *    (FlacMuxer), validado. Si no es fiable → Paso 2.
 *  - Paso 2: LOSSLESS (BTS) verificado fLaC; reporta Δ con bitDepth/sampleRate.
 *  - Paso 3: si el track original no da .flac → búsqueda de alternativas
 *    (GET /v1/search/tracks "{title} {artist}"), ranking puro
 *    (TidalParsers.rankFlacAlternatives) e intento de las 5 mejores con la
 *    misma cascada. Si ninguna da .flac → omite sin dejar .m4a.
 *
 * Se descartan Atmos (DOLBY_ATMOS/SONY_360RA) y códecs AAC/mp4a. El mensaje de
 * omisión incluye el motivo EXACTO (manifestMimeType, magic bytes en hex,
 * razón de FlacMuxer, HTTP/Atmos/remux). Nunca se degrada en silencio.
 */
class TidalDownloader(
    private val context: Context,
    private val auth: TidalAuthManager,
    private val api: TidalApiClient
) {

    /**
     * Secuencia única por archivo temporal. Combinada con [System.nanoTime]
     * garantiza cero colisiones de nombres (toff_raw_/toff_dl_/toff_dash_)
     * entre hilos de descarga simultáneos.
     */
    private val tempSeq = AtomicLong(0)

    data class Progress(
        val phase: String,
        val percent: Int, // -1 = desconocido
        val bytesDone: Long = 0L,
        val bytesTotal: Long = 0L
    )

    /**
     * @param skipped true SOLO cuando la pista se omite de verdad porque ya
     *   existe en disco o no hay FLAC disponible (tras cascada + alternativas).
     *   Un fallo de red/HTTP 429/timeout NO es un skip: viene con
     *   [networkError] = true y mensaje "error red/HTTP: …" para que la UI
     *   no lo reporte como "omitida".
     */
    data class Result(
        val success: Boolean,
        val savedUri: Uri?,
        val fileName: String?,
        val requestedQuality: String,
        val realQuality: String,
        val degraded: Boolean,
        val message: String,
        val skipped: Boolean = false,
        val networkError: Boolean = false
    )

    /** Resultado de producir un FLAC: archivo temporal validado o motivo exacto. */
    private class FlacOutcome(val file: File?, val detail: String)

    companion object {
        private const val TAG = "TidalDownloader"

        const val Q_HIRESS = "HI_RES_LOSSLESS"
        const val Q_LOSSLESS = "LOSSLESS"
        const val Q_HIGH = "HIGH"
        const val Q_LOW = "LOW"

        private const val MAX_INIT_BYTES = 8 * 1024 * 1024
        private const val MAX_FMP4_BYTES = 600L * 1024 * 1024
        private const val MB = 1024L * 1024L
        private const val MAX_ALTERNATIVES = 5

        /**
         * Patrones de fallo de red/HTTP (429, 5xx, timeouts, IOException)
         * para clasificar un Result como error de red y no como "omitida".
         */
        private val NET_ERROR_REGEX = Regex(
            "HTTP 429|HTTP 5\\d\\d|SocketTimeout|SocketException|ConnectException|" +
                "IOException|timeout|timed out|error red",
            RegexOption.IGNORE_CASE
        )
    }

    /** ¿El mensaje de diagnóstico describe un fallo de red/HTTP transitorio? */
    private fun looksLikeNetworkError(msg: String?): Boolean =
        !msg.isNullOrBlank() && NET_ERROR_REGEX.containsMatchIn(msg)

    fun download(
        track: TidalApiClient.SearchResult,
        requestedQuality: String,
        safTreeUri: Uri?,
        onProgress: (Progress) -> Unit
    ): Result {
        val expectedName = MediaStoreAudioWriter.cleanFileName(track.artist, track.title, "flac")
        // Si ya existe en disco/MediaStore/SAF (comparación normalizada) se
        // omite antes de pedir playbackInfo o descargar bytes.
        if (MediaStoreAudioWriter.existsAudio(context, expectedName, safTreeUri)) {
            return Result(
                false, null, expectedName, requestedQuality, "—", false,
                "omitida: ya existe $expectedName", skipped = true
            )
        }
        val guardKeys = TidalDownloadGuard.keysFor(track.trackId, expectedName)
        if (!TidalDownloadGuard.tryReserve(guardKeys)) {
            return Result(
                false, null, expectedName, requestedQuality, "—", false,
                "omitida: descarga ya en curso para $expectedName", skipped = true
            )
        }
        try {
            val session = auth.validSession()
                ?: return Result(
                    false, null, null, requestedQuality, "—", false,
                    "Sesión TIDAL no válida: " +
                        (auth.lastSessionError ?: "inicia sesión PKCE o importa auth.json")
                )

            // 1) Track original con la cascada FLAC-only.
            val orig = attemptFlac(
                session, track.trackId, track.artist, track.title, track.album,
                requestedQuality, safTreeUri, onProgress
            )
            if (orig.success) return orig
            if (orig.skipped) return orig
            // Fallo de red/HTTP persistente (429/5xx/timeout tras reintentos):
            // no martillar con las alternativas; la UI debe verlo como error.
            if (orig.networkError) return orig

            // 2) Búsqueda automática de alternativa .flac en máxima calidad.
            val candidates = try {
                val raw = api.searchFlacCandidates(
                    session, "${track.title} ${track.artist}", 15
                )
                TidalParsers.rankFlacAlternatives(
                    track.trackId, track.title, track.artist, track.durationSec, raw
                )
            } catch (t: Throwable) {
                Log.w(TAG, "búsqueda de alternativas falló", t)
                emptyList()
            }
            val top = candidates.take(MAX_ALTERNATIVES)
            var tried = 0
            for (c in top) {
                tried++
                onProgress(Progress("alt $tried/${top.size}", 0))
                val r = attemptFlac(
                    session, c.trackId, c.artist, c.title, "",
                    requestedQuality, safTreeUri, onProgress
                )
                if (r.success) {
                    val usedQ = r.realQuality.substringBefore(" • ")
                    val delta = if (r.degraded) " (Δ $requestedQuality→$usedQ)" else ""
                    return r.copy(
                        message = "✓ alt FLAC (#${c.trackId}): ${r.realQuality}$delta"
                    )
                }
                if (r.skipped) return r
                if (r.networkError) return r
            }

            // 3) Ninguna alternativa dio .flac → omitir sin escribir nada
            //    (skip REAL: la pista no tiene FLAC disponible).
            return Result(
                false, null, null, requestedQuality, "—", false,
                "omitida (sin .flac tras $tried alts · orig: ${orig.message})",
                skipped = true
            )
        } finally {
            TidalDownloadGuard.release(guardKeys)
        }
    }

    /**
     * Cascada FLAC-only para un trackId concreto. Éxito → Result con el FLAC
     * guardado; fallo → Result con diagnóstico EXACTO acumulado por calidad.
     */
    private fun attemptFlac(
        session: TidalAuthManager.Session,
        trackId: Long,
        artist: String,
        title: String,
        album: String,
        requestedQuality: String,
        safTreeUri: Uri?,
        onProgress: (Progress) -> Unit
    ): Result {
        val fileName = MediaStoreAudioWriter.cleanFileName(artist, title, "flac")
        if (MediaStoreAudioWriter.existsAudio(context, fileName, safTreeUri)) {
            return Result(
                false, null, fileName, requestedQuality, "—", false,
                "omitida: ya existe $fileName", skipped = true
            )
        }
        val cascade = TidalParsers.flacCascadeFor(requestedQuality)
        val firstQ = cascade.first()
        val diags = ArrayList<String>()
        var netError = false
        val tags = FlacMuxer.VorbisTags(
            title = title,
            artist = artist,
            album = album
        )

        for (q in cascade) {
            onProgress(Progress("info", 0))
            val info = api.getPlaybackInfo(session, trackId, q)
            if (info == null) {
                if (api.lastErrorIsNetwork || looksLikeNetworkError(api.lastError)) {
                    netError = true
                }
                diags.add("$q: playbackinfo HTTP/API ${api.lastError ?: "?"}")
                continue
            }
            if (TidalParsers.isAtmosOrSpatial(info.audioMode)) {
                diags.add("$q: Atmos/spatial (${info.audioMode}) mime=${info.manifestMimeType}")
                continue
            }
            val outcome = tryProduceFlac(session, info, tags, onProgress)
            if (outcome.file != null) {
                val save = saveFlacToDest(outcome.file, fileName, safTreeUri)
                outcome.file.delete()
                if (!save.success) {
                    return Result(false, null, null, requestedQuality, "—", false, save.message)
                }
                val degraded = (q != firstQ)
                return okResult(info, q, requestedQuality, degraded, save, fileName)
            }
            diags.add("$q: ${outcome.detail} mime=${info.manifestMimeType}")
        }
        val joined = diags.joinToString(" | ")
        return if (netError || looksLikeNetworkError(joined)) {
            // Fallo de red/HTTP (429/5xx/timeout): la pista PUEDE existir en
            // FLAC; sólo no se pudo contactar. Nunca es un "skip".
            Result(
                false, null, null, requestedQuality, "—", false,
                "error red/HTTP: $joined",
                skipped = false, networkError = true
            )
        } else {
            Result(
                false, null, null, requestedQuality, "—", false,
                joined,
                skipped = false
            )
        }
    }

    // --- Producción de FLAC (BTS o DASH), con motivo exacto ---

    private fun tryProduceFlac(
        session: TidalAuthManager.Session,
        info: TidalApiClient.PlaybackInfo,
        tags: FlacMuxer.VorbisTags,
        onProgress: (Progress) -> Unit
    ): FlacOutcome {
        val content = decodeManifest(info.manifestRaw)
            ?: return FlacOutcome(null, "manifest no decodificable")
        val head = content.trimStart()
        return when {
            head.startsWith("{") -> tryBtsFlac(session, content, info, tags, onProgress)
            head.startsWith("<") -> tryDashFlac(session, content, info, tags, onProgress)
            else -> FlacOutcome(null, "manifest desconocido (no JSON ni XML)")
        }
    }

    /** BTS: URL directa. Acepta FLAC nativo (fLaC) o fMP4 (ftyp) remuxeable. */
    private fun tryBtsFlac(
        session: TidalAuthManager.Session,
        jsonContent: String,
        info: TidalApiClient.PlaybackInfo,
        tags: FlacMuxer.VorbisTags,
        onProgress: (Progress) -> Unit
    ): FlacOutcome {
        val urls = try {
            JSONObject(jsonContent).optJSONArray("urls")
        } catch (_: Throwable) {
            null
        } ?: return FlacOutcome(null, "BTS sin urls[]")
        var url: String? = null
        for (i in 0 until urls.length()) {
            val u = urls.optString(i)
            if (u.isNotBlank()) {
                url = u
                break
            }
        }
        url ?: return FlacOutcome(null, "BTS urls vacías")
        return downloadBtsUrl(session, url, info, tags, onProgress)
    }

    private fun downloadBtsUrl(
        session: TidalAuthManager.Session,
        url: String,
        info: TidalApiClient.PlaybackInfo,
        tags: FlacMuxer.VorbisTags,
        onProgress: (Progress) -> Unit
    ): FlacOutcome {
        var tempRaw: File? = null
        var tempFmp4: File? = null
        var tempFlac: File? = null
        try {
            return withConnection(session, url) { conn ->
                val code = conn.responseCode
                if (code !in 200..299) return@withConnection FlacOutcome(null, "BTS: HTTP $code")
                val total = conn.contentLengthLong.coerceAtLeast(0L)
                conn.inputStream.use { input ->
                    // Primeros bytes: magic fLaC (FLAC nativo) o caja ftyp/moov (fMP4).
                    val head = readUpTo(input, 12)
                    val headLen = head.size
                    val magicHex = head.joinToString(" ") { "%02X".format(it) }
                    val isFlac = headLen >= 4 && FlacMuxer.isFlacMagic(head)
                    val isFmp4 = headLen >= 8 && looksLikeMp4Box(head, 4)

                    if (isFlac) {
                        val raw = File(context.cacheDir, "toff_raw_${System.nanoTime()}_${tempSeq.incrementAndGet()}.flac")
                        val flac = File(context.cacheDir, "toff_dl_${System.nanoTime()}_${tempSeq.incrementAndGet()}.flac")
                        tempRaw = raw
                        tempFlac = flac
                        raw.outputStream().buffered().use { out ->
                            out.write(head, 0, headLen)
                            copyWithProgress(input, out, total, headLen.toLong(), onProgress)
                        }
                        if (!FlacMuxer.validateFlacFile(raw)) {
                            return@withConnection FlacOutcome(
                                null, "BTS: FLAC inválido ($magicHex) tras descargar"
                            )
                        }
                        // Reemplaza/añade VORBIS_COMMENT con streaming a archivo.
                        val tagged = FlacMuxer.rewriteNativeFlacWithTags(raw, flac, tags)
                        if (!tagged.ok || !FlacMuxer.validateFlacFile(flac)) {
                            // Nunca perder la descarga por un fallo al reescribir tags.
                            flac.delete()
                            tempFlac = null
                            tempRaw = null
                            return@withConnection FlacOutcome(
                                raw,
                                "BTS: FLAC nativo ($magicHex, tags no aplicados: ${tagged.reason ?: "inválido"})"
                            )
                        }
                        raw.delete()
                        tempRaw = null
                        tempFlac = null
                        return@withConnection FlacOutcome(flac, "BTS: FLAC nativo (fLaC)")
                    }

                    val codec = info.codec
                    val codecFlacOrEmpty = codec.isNullOrBlank() || TidalParsers.codecsLooksFlac(codec)
                    if (isFmp4 && codecFlacOrEmpty) {
                        // fMP4 con códec flac/vacío → remux a .flac nativo antes de descartar.
                        val fmp4 = File(context.cacheDir, "toff_dl_${System.nanoTime()}_${tempSeq.incrementAndGet()}.fmp4")
                        tempFmp4 = fmp4
                        fmp4.outputStream().buffered().use { out ->
                            out.write(head, 0, headLen)
                            copyWithProgress(input, out, total, headLen.toLong(), onProgress)
                        }
                        if (fmp4.length() > MAX_FMP4_BYTES) {
                            return@withConnection FlacOutcome(
                                null, "BTS fMP4 demasiado grande (>${MAX_FMP4_BYTES} B)"
                            )
                        }
                        val flac = File(context.cacheDir, "toff_dl_${System.nanoTime()}_${tempSeq.incrementAndGet()}.flac")
                        tempFlac = flac
                        val outcome = FlacMuxer.remuxDetailedToFile(fmp4, flac, tags)
                        fmp4.delete()
                        if (!outcome.ok) {
                            return@withConnection FlacOutcome(
                                null, "BTS fMP4($magicHex) remux: ${outcome.reason}"
                            )
                        }
                        if (!FlacMuxer.validateFlacFile(flac)) {
                            return@withConnection FlacOutcome(
                                null, "BTS fMP4 remux: FLAC inválido"
                            )
                        }
                        tempFlac = null
                        return@withConnection FlacOutcome(
                            flac, "BTS fMP4($magicHex) → remux FLAC"
                        )
                    }

                    return@withConnection FlacOutcome(
                        null,
                        "BTS: magic $magicHex no es FLAC ni fMP4 remuxeable (codec=${codec ?: "?"})"
                    )
                }
            }
        } catch (t: Throwable) {
            return FlacOutcome(
                null, "BTS: ${t.javaClass.simpleName}: ${t.message ?: "error"}"
            )
        } finally {
            // Solo se borran los temporales que no se retornaron con éxito
            // (en éxito el archivo retornado se pone a null antes de salir).
            try {
                tempRaw?.delete()
            } catch (_: Throwable) {
            }
            try {
                tempFmp4?.delete()
            } catch (_: Throwable) {
            }
            try {
                tempFlac?.delete()
            } catch (_: Throwable) {
            }
        }
    }

    /** DASH: solo códec FLAC; remux a .flac nativo validado, o motivo exacto. */
    private fun tryDashFlac(
        session: TidalAuthManager.Session,
        mpdXml: String,
        info: TidalApiClient.PlaybackInfo,
        tags: FlacMuxer.VorbisTags,
        onProgress: (Progress) -> Unit
    ): FlacOutcome {
        val plan = try {
            parseDash(mpdXml)
        } catch (_: Throwable) {
            null
        } ?: return FlacOutcome(null, "DASH: MPD no parseable")
        if (plan.segmentCount <= 0L) return FlacOutcome(null, "DASH: sin segmentos determinables")
        if (plan.codecs != null && !TidalParsers.codecsLooksFlac(plan.codecs)) {
            return FlacOutcome(null, "DASH: códec no-FLAC (${plan.codecs})")
        }
        val fmp4 = File(context.cacheDir, "toff_dash_${System.nanoTime()}_${tempSeq.incrementAndGet()}.fmp4")
        var tempFlac: File? = null
        try {
            val err = downloadDashToFile(session, plan, fmp4, onProgress)
            if (err != null) return FlacOutcome(null, "DASH: $err")
            val flac = File(context.cacheDir, "toff_dl_${System.nanoTime()}_${tempSeq.incrementAndGet()}.flac")
            tempFlac = flac
            val outcome = FlacMuxer.remuxDetailedToFile(fmp4, flac, tags)
            if (!outcome.ok) {
                return FlacOutcome(null, "DASH remux: ${outcome.reason}")
            }
            if (!FlacMuxer.validateFlacFile(flac)) {
                return FlacOutcome(null, "DASH remux: FLAC inválido")
            }
            tempFlac = null
            return FlacOutcome(
                flac,
                "DASH fMP4(codecs=${plan.codecs ?: "?"}) → remux FLAC"
            )
        } catch (t: Throwable) {
            return FlacOutcome(
                null, "DASH: ${t.javaClass.simpleName}: ${t.message ?: "error"}"
            )
        } finally {
            try {
                fmp4.delete()
            } catch (_: Throwable) {
            }
            try {
                tempFlac?.delete()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Descarga init + segmentos DASH directamente a un archivo temporal
     * (streaming, sin acumular el fMP4 en RAM). Cada conexión se desconecta
     * en [withStream] al terminar o fallar.
     *
     * @return null si tuvo éxito; mensaje de error descriptivo si falló.
     */
    private fun downloadDashToFile(
        session: TidalAuthManager.Session,
        plan: DashPlan,
        dest: File,
        onProgress: (Progress) -> Unit
    ): String? {
        try {
            dest.outputStream().buffered(64 * 1024).use { out ->
                val buf = ByteArray(32768)
                var total = 0L

                if (!plan.initTemplate.isNullOrBlank()) {
                    val initUrl = resolveUrl(
                        plan.baseUrl, expandTemplate(plan.initTemplate, plan)
                    ) ?: return "URL de inicialización no resuelta"
                    var initBytes = 0L
                    withStream(session, initUrl) { input ->
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            initBytes += r
                            total += r
                            if (initBytes > MAX_INIT_BYTES) {
                                throw IOException("init DASH demasiado grande (>${MAX_INIT_BYTES} B)")
                            }
                            if (total > MAX_FMP4_BYTES) {
                                throw IOException("fMP4 DASH demasiado grande (>${MAX_FMP4_BYTES} B)")
                            }
                            out.write(buf, 0, r)
                        }
                    }
                    if (initBytes <= 0L) return "init DASH vacío"
                }

                val mediaTemplate = plan.mediaTemplate ?: return "DASH sin plantilla de segmentos"
                if (plan.segmentCount > Int.MAX_VALUE.toLong()) return "DASH con demasiados segmentos"
                val segCount = plan.segmentCount.toInt()
                for (i in 0 until segCount) {
                    val number = plan.startNumber + i
                    val time = if (i < plan.timelineTs.size) {
                        plan.timelineTs[i].toString()
                    } else "0"
                    val segUrl = resolveUrl(
                        plan.baseUrl,
                        expandTemplate(mediaTemplate, plan)
                            .replace("\$Number\$", number.toString())
                            .replace("\$Time\$", time)
                    ) ?: return "URL de segmento no resuelta"
                    withStream(session, segUrl) { input ->
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            total += r
                            if (total > MAX_FMP4_BYTES) {
                                throw IOException("fMP4 DASH demasiado grande (>${MAX_FMP4_BYTES} B)")
                            }
                            out.write(buf, 0, r)
                        }
                    }
                    onProgress(
                        Progress(
                            "dash",
                            ((i + 1) * 100 / segCount.coerceAtLeast(1)).coerceIn(0, 100)
                        )
                    )
                }
            }
            return null
        } catch (t: Throwable) {
            return "${t.javaClass.simpleName}: ${t.message ?: "error descargando DASH"}"
        }
    }

    private fun saveFlacToDest(
        temp: File,
        fileName: String,
        safTreeUri: Uri?
    ): MediaStoreAudioWriter.SaveResult {
        return try {
            FileInputStream(temp).use { input ->
                MediaStoreAudioWriter.saveAudio(context, input, fileName, "audio/flac", safTreeUri)
            }
        } catch (t: Throwable) {
            MediaStoreAudioWriter.SaveResult(
                false, null, null,
                "Error al guardar: ${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    private fun okResult(
        info: TidalApiClient.PlaybackInfo,
        usedQ: String,
        requestedQ: String,
        degraded: Boolean,
        save: MediaStoreAudioWriter.SaveResult,
        fileName: String
    ): Result {
        val realQuality = buildString {
            append(info.audioQuality ?: usedQ)
            append(" • FLAC")
            info.bitDepth?.let { append(" $it-bit") }
            info.sampleRate?.let { append("/${it}Hz") }
        }
        val warnings = ArrayList<String>()
        if (degraded) {
            warnings.add("⚠ calidad: $requestedQ → $usedQ (la superior no entregó .flac)")
        }
        val msg = buildString {
            append("Descargado: $fileName ($realQuality)")
            if (save.message.isNotBlank()) append(" — ${save.message}")
            if (warnings.isNotEmpty()) append("\n").append(warnings.joinToString("\n"))
        }
        Log.i(TAG, msg)
        return Result(true, save.uri, fileName, requestedQ, realQuality, degraded, msg)
    }

    private fun decodeManifest(raw: String): String? {
        for (flags in intArrayOf(Base64.DEFAULT, Base64.URL_SAFE)) {
            try {
                val bytes = Base64.decode(raw, flags)
                if (bytes.isNotEmpty()) return String(bytes, Charsets.UTF_8)
            } catch (_: Throwable) {
            }
        }
        val t = raw.trimStart()
        return if (t.startsWith("{") || t.startsWith("<")) t else null
    }

    // --- Helpers de stream ---

    private fun readUpTo(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r <= 0) break
            off += r
        }
        return if (off == n) buf else buf.copyOf(off)
    }

    private fun copyWithProgress(
        input: InputStream,
        out: java.io.OutputStream,
        total: Long,
        already: Long,
        onProgress: (Progress) -> Unit
    ) {
        var done = already
        var lastPct = -1
        var lastReported = 0L
        val buf = ByteArray(32768)
        while (true) {
            val r = input.read(buf)
            if (r <= 0) break
            out.write(buf, 0, r)
            done += r
            if (total > 0) {
                val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                if (pct != lastPct) {
                    lastPct = pct
                    onProgress(Progress("descarga", pct, done, total))
                }
            } else if (done - lastReported >= MB) {
                lastReported = done
                onProgress(Progress("descarga", -1, done, 0))
            }
        }
    }

    /** ¿La caja en [typeOffset] es un tipo MP4/fMP4 conocido (ftyp/moov/…)? */
    private fun looksLikeMp4Box(head: ByteArray, typeOffset: Int): Boolean {
        if (head.size < typeOffset + 4) return false
        val type = String(head, typeOffset, 4, Charsets.US_ASCII)
        return type == "ftyp" || type == "moov" || type == "styp" ||
            type == "mdat" || type == "wide" || type == "free" || type == "skip" || type == "moof"
    }

    // --- Parseo DASH / MPD ---

    private data class DashPlan(
        val baseUrl: String?,
        val initTemplate: String?,
        val mediaTemplate: String?,
        val startNumber: Long,
        val repId: String,
        val bandwidth: String,
        val segmentCount: Long,
        val timelineTs: List<Long>,
        val codecs: String?
    )

    private fun parseDash(mpdXml: String): DashPlan? {
        val parser = Xml.newPullParser()
        parser.setInput(java.io.ByteArrayInputStream(mpdXml.toByteArray(Charsets.UTF_8)), null)

        var baseUrl: String? = null
        var lastTag = ""
        var inAudioSet = true
        var repId = ""
        var bandwidth = "0"
        var repCodecs: String? = null
        var setCodecs: String? = null
        var initTemplate: String? = null
        var mediaTemplate: String? = null
        var startNumber = 1L
        var segDurationTs = 0L
        var timescale = 1L
        var presDurationSec = 0.0
        val timelineTs = ArrayList<Long>()
        var lastTSampleEnd = 0L

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    lastTag = parser.name ?: ""
                    when (lastTag) {
                        "MPD" -> {
                            presDurationSec = parseIsoDuration(
                                parser.getAttributeValue(null, "mediaPresentationDuration")
                            )
                        }
                        "AdaptationSet" -> {
                            val m = parser.getAttributeValue(null, "mimeType").orEmpty()
                            if (m.isNotBlank()) inAudioSet = m.contains("audio", ignoreCase = true)
                            setCodecs = parser.getAttributeValue(null, "codecs")?.ifBlank { null }
                                ?: setCodecs
                        }
                        "Representation" -> {
                            if (inAudioSet) {
                                repId = parser.getAttributeValue(null, "id").orEmpty()
                                bandwidth = parser.getAttributeValue(null, "bitrate").orEmpty()
                                    .ifBlank { "0" }
                                repCodecs = parser.getAttributeValue(null, "codecs")
                                    ?.ifBlank { null } ?: repCodecs
                            }
                        }
                        "SegmentTemplate" -> {
                            initTemplate = parser.getAttributeValue(null, "initialization")
                            mediaTemplate = parser.getAttributeValue(null, "media")
                            startNumber = parser.getAttributeValue(null, "startNumber")
                                ?.toLongOrNull() ?: 1L
                            segDurationTs = parser.getAttributeValue(null, "duration")
                                ?.toLongOrNull() ?: 0L
                            timescale = parser.getAttributeValue(null, "timescale")
                                ?.toLongOrNull() ?: 1L
                        }
                        "S" -> {
                            val d = parser.getAttributeValue(null, "d")?.toLongOrNull() ?: 0L
                            val r = parser.getAttributeValue(null, "r")?.toLongOrNull() ?: 0L
                            val t = parser.getAttributeValue(null, "t")?.toLongOrNull()
                                ?: lastTSampleEnd
                            var ts = t
                            repeat((r + 1).toInt().coerceIn(1, 200000)) {
                                timelineTs.add(ts)
                                ts += d
                            }
                            lastTSampleEnd = ts
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (lastTag == "BaseURL") {
                        val txt = parser.text?.trim().orEmpty()
                        if (txt.isNotEmpty()) baseUrl = txt
                    }
                }
            }
            event = parser.next()
        }

        val count: Long = when {
            timelineTs.isNotEmpty() -> timelineTs.size.toLong()
            segDurationTs > 0 && timescale > 0 && presDurationSec > 0.0 ->
                ceil(presDurationSec * timescale / segDurationTs).toLong()
            else -> -1L
        }
        if (count <= 0L) return null

        return DashPlan(
            baseUrl = baseUrl,
            initTemplate = initTemplate,
            mediaTemplate = mediaTemplate,
            startNumber = startNumber,
            repId = repId,
            bandwidth = bandwidth,
            segmentCount = count,
            timelineTs = timelineTs,
            codecs = repCodecs ?: setCodecs
        )
    }

    private fun expandTemplate(template: String, plan: DashPlan): String {
        return template
            .replace("\$RepresentationID\$", plan.repId)
            .replace("\$Bandwidth\$", plan.bandwidth)
    }

    private fun resolveUrl(baseUrl: String?, template: String): String? {
        val t = template.trim()
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
        val base = baseUrl?.trim()?.trimEnd('/') ?: return null
        return "$base/${t.trimStart('/')}"
    }

    private fun parseIsoDuration(iso: String?): Double {
        if (iso.isNullOrBlank()) return 0.0
        return try {
            val m = Regex(
                "PT(?:(\\d+(?:[.,]\\d+)?)H)?(?:(\\d+(?:[.,]\\d+)?)M)?(?:([\\d.,]+)S)?",
                RegexOption.IGNORE_CASE
            ).find(iso) ?: return 0.0
            val h = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: 0.0
            val min = m.groupValues[2].replace(',', '.').toDoubleOrNull() ?: 0.0
            val s = m.groupValues[3].replace(',', '.').toDoubleOrNull() ?: 0.0
            h * 3600 + min * 60 + s
        } catch (_: Throwable) {
            0.0
        }
    }

    // --- HTTP helpers ---

    private inline fun <T> withConnection(
        session: TidalAuthManager.Session,
        url: String,
        block: (HttpURLConnection) -> T
    ): T {
        val conn = api.openWithRedirects(url, session)
        try {
            return block(conn)
        } finally {
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Abre [url] en streaming y garantiza cerrar el InputStream y llamar a
     * [HttpURLConnection.disconnect] en `finally` (evita fugas de sockets/TLS).
     */
    private inline fun <T> withStream(
        session: TidalAuthManager.Session,
        url: String,
        block: (InputStream) -> T
    ): T = withConnection(session, url) { conn ->
        val code = conn.responseCode
        if (code !in 200..299) throw IOException("HTTP $code en $url")
        conn.inputStream.use { input -> block(input) }
    }
}
