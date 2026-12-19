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
import java.io.IOException
import java.io.InputStream
import kotlin.math.ceil

/**
 * Descarga TIDAL en Kotlin nativo — REGLA DURA: SOLO .flac reales.
 *
 * El downloader NUNCA guarda .m4a/.mp4. Antes de tocar la carpeta final, el
 * audio se baja/produce a un temporal en cacheDir y se valida que empiece por
 * los magic bytes "fLaC" (0x66 0x4C 0x61 0x43). Si no es FLAC, se borra el
 * temporal y se intenta el siguiente paso de la cascada; si nada produce FLAC,
 * se OMITE la descarga sin escribir nada.
 *
 * Cascada FLAC-only (TidalParsers.flacCascadeFor):
 *  - Paso 1 (MAX): HI_RES_LOSSLESS.
 *      * BTS con flujo FLAC real (magic "fLaC") → se guarda .flac (máxima calidad).
 *      * DASH-MPD con códec FLAC dentro de fMP4 → remux a .flac nativo en Kotlin
 *        puro (STREAMINFO de dfLa + frames de mdat, cabecera "fLaC"), validado.
 *        Si no es fiable o el códec no es flac → NO se guarda .m4a, paso 2.
 *  - Paso 2: LOSSLESS (BTS) verificado "fLaC". Si se usa tras fallar HI_RES, se
 *    reporta la degradación Δ con bitDepth/sampleRate reales.
 *  - Paso 3: si nada entrega .flac válido → se omite y se reporta
 *    "omitida (solo .m4a: {audioQuality}/{codec})".
 *
 * Se descartan manifestos/pistas Atmos (DOLBY_ATMOS/SONY_360RA, ac-4/ec-3/mha1)
 * y códecs AAC/mp4a. La calidad se reporta siempre con los valores REALES de la
 * API; nunca se degrada en silencio.
 */
class TidalDownloader(
    private val context: Context,
    private val auth: TidalAuthManager,
    private val api: TidalApiClient
) {

    data class Progress(
        val phase: String,
        val percent: Int, // -1 = desconocido
        val bytesDone: Long = 0L,
        val bytesTotal: Long = 0L
    )

    data class Result(
        val success: Boolean,
        val savedUri: Uri?,
        val fileName: String?,
        val requestedQuality: String,
        val realQuality: String,
        val degraded: Boolean,
        val message: String
    )

    companion object {
        private const val TAG = "TidalDownloader"

        const val Q_HIRESS = "HI_RES_LOSSLESS"
        const val Q_LOSSLESS = "LOSSLESS"
        const val Q_HIGH = "HIGH"
        const val Q_LOW = "LOW"

        private const val MAX_INIT_BYTES = 8 * 1024 * 1024
        private const val MAX_DASH_BYTES = 600L * 1024 * 1024
        private const val MB = 1024L * 1024L
    }

    fun download(
        track: TidalApiClient.SearchResult,
        requestedQuality: String,
        safTreeUri: Uri?,
        onProgress: (Progress) -> Unit
    ): Result {
        val session = auth.validSession()
            ?: return Result(
                false, null, null, requestedQuality, "—", false,
                "Sesión TIDAL no válida: " +
                    (auth.lastSessionError ?: "inicia sesión PKCE o importa auth.json")
            )

        val cascade = TidalParsers.flacCascadeFor(requestedQuality)
        val firstQ = cascade.first()
        var lastRejectedQ: String? = null
        var lastCodec: String? = null
        var lastApiErr: String? = null

        for (q in cascade) {
            onProgress(Progress("info", 0))
            val info = api.getPlaybackInfo(session, track.trackId, q)
            if (info == null) {
                lastApiErr = api.lastError
                Log.w(TAG, "calidad $q: API sin manifest (${api.lastError})")
                continue
            }
            // Descartar Atmos / spatial (no es estéreo FLAC).
            if (TidalParsers.isAtmosOrSpatial(info.audioMode)) {
                lastRejectedQ = info.audioQuality ?: q
                lastCodec = info.codec ?: "atmos"
                Log.i(TAG, "calidad $q: descartada por audioMode Atmos/spatial (${info.audioMode})")
                continue
            }
            // Producir un .flac real en temporal (BTS magic o remux DASH); nunca .m4a.
            val temp = tryProduceFlac(session, info, onProgress)
            if (temp != null) {
                val fileName = MediaStoreAudioWriter.cleanFileName(track.artist, track.title, "flac")
                val save = saveFlacToDest(temp, fileName, safTreeUri)
                temp.delete()
                if (!save.success) {
                    return Result(false, null, null, requestedQuality, "—", false, save.message)
                }
                val degraded = (q != firstQ)
                return okResult(info, track, q, requestedQuality, degraded, save, fileName)
            }
            // Esta calidad no entregó .flac; registrar lo rechazado y seguir.
            lastRejectedQ = info.audioQuality ?: q
            lastCodec = info.codec ?: codecFromManifest(info) ?: "m4a"
            Log.i(TAG, "calidad $q: no entregó .flac (codec=${lastCodec}); siguiente paso")
        }

        // Nada en la cascada produjo .flac → OMITIR, no escribir nada en disco.
        return if (lastRejectedQ == null && lastApiErr != null) {
            Result(
                false, null, null, requestedQuality, "—", false,
                "La API rechazó las calidades (${cascade.joinToString()}). Último error: $lastApiErr"
            )
        } else {
            Result(
                false, null, null, requestedQuality, "—", false,
                "omitida (solo .m4a: ${lastRejectedQ ?: "?"}/${lastCodec ?: "?"})"
            )
        }
    }

    // --- Producción de FLAC (temporal validado) ---

    private fun tryProduceFlac(
        session: TidalAuthManager.Session,
        info: TidalApiClient.PlaybackInfo,
        onProgress: (Progress) -> Unit
    ): File? {
        val content = decodeManifest(info.manifestRaw) ?: return null
        val head = content.trimStart()
        return when {
            head.startsWith("{") -> tryBtsFlac(session, content, onProgress)
            head.startsWith("<") -> tryDashFlac(session, content, onProgress)
            else -> null
        }
    }

    /** BTS: URL directa; solo se acepta si el flujo empieza por "fLaC". */
    private fun tryBtsFlac(
        session: TidalAuthManager.Session,
        jsonContent: String,
        onProgress: (Progress) -> Unit
    ): File? {
        val urls = try {
            JSONObject(jsonContent).optJSONArray("urls")
        } catch (_: Throwable) {
            null
        } ?: return null
        var url: String? = null
        for (i in 0 until urls.length()) {
            val u = urls.optString(i)
            if (u.isNotBlank()) {
                url = u
                break
            }
        }
        url ?: return null
        return downloadStreamToTempIfFlac(session, url, onProgress)
    }

    /**
     * Descarga una URL directa a un temporal SOLO si sus primeros 4 bytes son
     * "fLaC". Si no (m4a/aac), aborta sin crear/escribir nada y devuelve null.
     */
    private fun downloadStreamToTempIfFlac(
        session: TidalAuthManager.Session,
        url: String,
        onProgress: (Progress) -> Unit
    ): File? {
        val conn = try {
            api.openWithRedirects(url, session)
        } catch (_: Throwable) {
            return null
        }
        var temp: File? = null
        try {
            val code = conn.responseCode
            if (code !in 200..299) return null
            val input = conn.inputStream
            val total = conn.contentLengthLong.coerceAtLeast(0L)

            // Magic bytes ANTES de crear el temporal: si no es FLAC, rechazar.
            val head = ByteArray(4)
            if (!readN(input, head, 4)) return null
            if (!FlacMuxer.isFlacMagic(head)) return null // m4a/aac → reject, no se escribe

            temp = File(context.cacheDir, "toff_dl_${System.nanoTime()}.tmp")
            var done = 0L
            var lastPct = -1
            var lastReportedBytes = 0L
            temp.outputStream().use { out ->
                out.write(head)
                done += 4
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
                    } else if (done - lastReportedBytes >= MB) {
                        lastReportedBytes = done
                        onProgress(Progress("descarga", -1, done, 0))
                    }
                }
            }
            val t = temp
            if (t == null || !FlacMuxer.validateFlacFile(t)) {
                temp?.delete()
                return null
            }
            return t
        } catch (_: Throwable) {
            temp?.delete()
            return null
        } finally {
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /** DASH: solo códec FLAC; remux a .flac nativo validado, o null. */
    private fun tryDashFlac(
        session: TidalAuthManager.Session,
        mpdXml: String,
        onProgress: (Progress) -> Unit
    ): File? {
        val plan = try {
            parseDash(mpdXml)
        } catch (_: Throwable) {
            null
        } ?: return null
        if (plan.segmentCount <= 0L) return null
        // FLAC-only: códec explícitamente no-FLAC (aac/ac-4/ec-3/mha1/…) → rechazar.
        if (plan.codecs != null && !TidalParsers.codecsLooksFlac(plan.codecs)) return null

        val fmp4 = downloadDashToBytes(session, plan, onProgress) ?: return null
        val flac = FlacMuxer.remuxFlacFromFmp4(fmp4) ?: return null

        var temp: File? = null
        try {
            temp = File(context.cacheDir, "toff_dl_${System.nanoTime()}.flac")
            temp.outputStream().use { it.write(flac) }
            if (!FlacMuxer.validateFlacFile(temp)) {
                temp.delete()
                return null
            }
            return temp
        } catch (_: Throwable) {
            temp?.delete()
            return null
        }
    }

    /** Descarga init + segmentos DASH a un blob fMP4 en memoria (con tope). */
    private fun downloadDashToBytes(
        session: TidalAuthManager.Session,
        plan: DashPlan,
        onProgress: (Progress) -> Unit
    ): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        var total = 0L

        if (!plan.initTemplate.isNullOrBlank()) {
            val initUrl = resolveUrl(plan.baseUrl, expandTemplate(plan.initTemplate, plan))
                ?: return null
            val initBytes = try {
                fetchBytes(session, initUrl, MAX_INIT_BYTES)
            } catch (_: Throwable) {
                return null
            }
            if (initBytes.isEmpty()) return null
            total += initBytes.size
            if (total > MAX_DASH_BYTES) return null
            out.write(initBytes)
        }

        val mediaTemplate = plan.mediaTemplate ?: return null
        val segCount = plan.segmentCount.toInt()
        for (i in 0 until segCount) {
            val number = plan.startNumber + i
            val time = if (i < plan.timelineTs.size) plan.timelineTs[i].toString() else "0"
            val segUrl = resolveUrl(
                plan.baseUrl,
                expandTemplate(mediaTemplate, plan)
                    .replace("\$Number\$", number.toString())
                    .replace("\$Time\$", time)
            ) ?: return null
            val stream = try {
                fetchStream(session, segUrl)
            } catch (_: Throwable) {
                return null
            }
            stream.use { s ->
                val buf = ByteArray(32768)
                while (true) {
                    val r = s.read(buf)
                    if (r <= 0) break
                    total += r
                    if (total > MAX_DASH_BYTES) return null
                    out.write(buf, 0, r)
                }
            }
            onProgress(Progress("dash", ((i + 1) * 100 / segCount.coerceAtLeast(1)).coerceIn(0, 100)))
        }
        return out.toByteArray()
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
        track: TidalApiClient.SearchResult,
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

    private fun codecFromManifest(info: TidalApiClient.PlaybackInfo): String? {
        val content = decodeManifest(info.manifestRaw) ?: return info.codec
        if (content.trimStart().startsWith("<")) {
            val m = Regex("codecs=\"([^\"]+)\"").find(content)
            return m?.groupValues?.get(1) ?: info.codec
        }
        return info.codec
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

    private fun readN(input: InputStream, dst: ByteArray, n: Int): Boolean {
        var off = 0
        while (off < n) {
            val r = input.read(dst, off, n - off)
            if (r <= 0) return false
            off += r
        }
        return true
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

    private fun fetchBytes(session: TidalAuthManager.Session, url: String, maxBytes: Int): ByteArray {
        val conn = api.openWithRedirects(url, session)
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("HTTP $code en $url")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16384)
            conn.inputStream.use { input ->
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    out.write(buf, 0, r)
                    if (out.size() > maxBytes) throw IOException("inicialización excesiva")
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchStream(session: TidalAuthManager.Session, url: String): InputStream {
        val conn = api.openWithRedirects(url, session)
        val code = conn.responseCode
        if (code !in 200..299) {
            conn.disconnect()
            throw IOException("HTTP $code en $url")
        }
        return conn.inputStream
    }
}
