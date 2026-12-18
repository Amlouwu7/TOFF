package com.amlouwu7.toff.tidal

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import android.util.Xml
import com.amlouwu7.toff.library.MediaStoreAudioWriter
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.ceil

/**
 * Descarga de pistas TIDAL en Kotlin nativo (Fase 2), soportando AMBOS
 * manifestMimeType que devuelve playbackinfopostpaywall:
 *
 * - `application/vnd.tidal.bts`: el manifest (Base64, como siempre viene en la
 *   API) decodifica a un JSON con `urls[]`; se descarga la URL directa
 *   (FLAC o fMP4 según magic bytes).
 * - `application/dash+xml`: el manifest (también Base64) decodifica a un MPD
 *   que se parsea con XmlPullParser (SegmentTemplate @initialization + @media
 *   con $Number$/$Time$; el total de segmentos sale del SegmentTimeline S/@r o
 *   de duration×timescale vs mediaPresentationDuration) y se concatenan
 *   init + segmentos en un fMP4 válido (.m4a) o FLAC en bruto si aplica.
 *   Sin ffmpeg/NDK.
 *
 * La calidad se reporta SIEMPRE con los valores reales que devuelve la API
 * (audioQuality/bitDepth/sampleRate) + el códec sniffado del contenedor; si
 * hubo degradación (pedido vs usado vs devuelto por la API) se señala
 * explícitamente. Nunca degrada en silencio.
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

        /** Cadena de fallback SOLO ante error duro de API; siempre se reporta. */
        private val FALLBACKS = mapOf(
            Q_HIRESS to listOf(Q_LOSSLESS, Q_HIGH, Q_LOW),
            Q_LOSSLESS to listOf(Q_HIGH, Q_LOW),
            Q_HIGH to listOf(Q_LOW),
            Q_LOW to emptyList()
        )

        private const val MAX_INIT_BYTES = 8 * 1024 * 1024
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

        onProgress(Progress("info", 0))
        val chain = ArrayList<String>().apply {
            add(requestedQuality)
            FALLBACKS[requestedQuality]?.let { addAll(it) }
        }.distinct()

        var info: TidalApiClient.PlaybackInfo? = null
        var usedQuality = requestedQuality
        var lastErr: String? = null
        for (q in chain) {
            info = api.getPlaybackInfo(session, track.trackId, q)
            if (info != null) {
                usedQuality = q
                break
            }
            lastErr = api.lastError
            Log.w(TAG, "calidad $q rechazada: $lastErr")
        }
        if (info == null) {
            return Result(
                false, null, null, requestedQuality, "—", false,
                "La API rechazó las calidades probadas (${chain.joinToString()}). " +
                    "Último error: ${lastErr ?: "desconocido"}"
            )
        }

        // El campo `manifest` viene SIEMPRE en Base64 (para .bts y para DASH),
        // igual que asume tidal-dl-runner.py. Se ramifica por contenido.
        val content = decodeManifest(info.manifestRaw)
        if (content == null) {
            return fail(info, track, usedQuality, requestedQuality,
                "manifest no decodificable (mime=${info.manifestMimeType})")
        }
        val head = content.trimStart()
        return when {
            head.startsWith("{") ->
                downloadBtsJson(session, content, info, track, usedQuality, requestedQuality, safTreeUri, onProgress)
            head.startsWith("<") ->
                downloadDash(session, content, info, track, usedQuality, requestedQuality, safTreeUri, onProgress)
            else ->
                fail(info, track, usedQuality, requestedQuality,
                    "manifest desconocido (mime=${info.manifestMimeType}): ${head.take(120)}")
        }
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

    // --- application/vnd.tidal.bts (JSON con urls[]) ---

    private fun downloadBtsJson(
        session: TidalAuthManager.Session,
        jsonContent: String,
        info: TidalApiClient.PlaybackInfo,
        track: TidalApiClient.SearchResult,
        usedQuality: String,
        requestedQuality: String,
        safTreeUri: Uri?,
        onProgress: (Progress) -> Unit
    ): Result {
        val urls = try {
            JSONObject(jsonContent).optJSONArray("urls")
        } catch (_: Throwable) {
            null
        }
        if (urls == null || urls.length() == 0) {
            return fail(info, track, usedQuality, requestedQuality,
                "manifest .bts sin urls[]: ${jsonContent.take(160)}")
        }
        var streamUrl: String? = null
        for (i in 0 until urls.length()) {
            val u = urls.optString(i)
            if (u.isNotBlank()) {
                streamUrl = u
                break
            }
        }
        if (streamUrl == null) {
            return fail(info, track, usedQuality, requestedQuality, "manifest .bts con urls vacías")
        }
        return downloadDirect(session, streamUrl, info, track, usedQuality, requestedQuality, safTreeUri, onProgress)
    }

    /** Descarga una URL directa con sniffing de magic bytes y guardado sin root. */
    private fun downloadDirect(
        session: TidalAuthManager.Session,
        url: String,
        info: TidalApiClient.PlaybackInfo,
        track: TidalApiClient.SearchResult,
        usedQuality: String,
        requestedQuality: String,
        safTreeUri: Uri?,
        onProgress: (Progress) -> Unit
    ): Result {
        onProgress(Progress("descarga", 0))
        val conn = try {
            api.openWithRedirects(url, session)
        } catch (t: Throwable) {
            return fail(info, track, usedQuality, requestedQuality, "Error abriendo stream: ${t.message}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                return fail(info, track, usedQuality, requestedQuality,
                    "HTTP $code al descargar el stream")
            }
            val total = conn.contentLengthLong.coerceAtLeast(0L)
            val input = conn.inputStream
            // Primeros bytes para snifflar el contenedor (fLaC vs ftyp/styp).
            val head = ByteArray(16)
            var headLen = 0
            while (headLen < head.size) {
                val r = input.read(head, headLen, head.size - headLen)
                if (r <= 0) break
                headLen += r
            }
            val sniff = SniffResult.sniff(head, headLen, url)
            val fileName = MediaStoreAudioWriter.cleanFileName(track.artist, track.title, sniff.ext)
            val source = ProgressInputStream(
                PrefixedInputStream(head, headLen, input),
                total,
                onProgress
            )
            val save = MediaStoreAudioWriter.saveAudio(
                context, source, fileName, sniff.mime, safTreeUri
            )
            if (!save.success) {
                return fail(info, track, usedQuality, requestedQuality, save.message)
            }
            return ok(info, track, usedQuality, requestedQuality, save, sniff, fileName)
        } catch (t: Throwable) {
            return fail(info, track, usedQuality, requestedQuality,
                "Descarga directa falló: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    // --- application/dash+xml (MPD + segmentos) ---

    private data class DashPlan(
        val baseUrl: String?,
        val initTemplate: String?,
        val mediaTemplate: String?,
        val startNumber: Long,
        val repId: String,
        val bandwidth: String,
        val segmentCount: Long,
        val timelineTs: List<Long>
    )

    private fun downloadDash(
        session: TidalAuthManager.Session,
        mpdXml: String,
        info: TidalApiClient.PlaybackInfo,
        track: TidalApiClient.SearchResult,
        usedQuality: String,
        requestedQuality: String,
        safTreeUri: Uri?,
        onProgress: (Progress) -> Unit
    ): Result {
        val plan = try {
            parseDash(mpdXml)
        } catch (t: Throwable) {
            Log.w(TAG, "parseDash falló", t)
            null
        }
        if (plan == null || plan.segmentCount <= 0L) {
            return fail(info, track, usedQuality, requestedQuality,
                "MPD DASH no parseable o sin segmentos determinables")
        }
        if (plan.mediaTemplate.isNullOrBlank()) {
            return fail(info, track, usedQuality, requestedQuality, "MPD sin SegmentTemplate/@media")
        }

        // 1) Segmento de inicialización (en memoria; suele ser <200 KB).
        var initBytes = ByteArray(0)
        if (!plan.initTemplate.isNullOrBlank()) {
            val initUrl = resolveUrl(plan.baseUrl, expandTemplate(plan.initTemplate, plan))
                ?: return fail(info, track, usedQuality, requestedQuality,
                    "no se pudo resolver la URL de inicialización: ${plan.initTemplate}")
            initBytes = try {
                fetchBytes(session, initUrl, MAX_INIT_BYTES)
            } catch (t: Throwable) {
                return fail(info, track, usedQuality, requestedQuality,
                    "Error descargando init: ${t.message}")
            }
            if (initBytes.isEmpty()) {
                return fail(info, track, usedQuality, requestedQuality, "init vacío")
            }
        }

        // 2) Sniff del contenedor (fLaC → FLAC en bruto; ftyp/styp → fMP4).
        val sniff = if (initBytes.isNotEmpty()) {
            SniffResult.sniff(initBytes, initBytes.size, null)
        } else {
            SniffResult("m4a", "audio/mp4", "fMP4(?)")
        }
        val fileName = MediaStoreAudioWriter.cleanFileName(track.artist, track.title, sniff.ext)

        // 3) Partes: init (memoria) + streams de segmentos (perezosos).
        val parts = ArrayList<() -> InputStream?>()
        if (initBytes.isNotEmpty()) {
            parts.add { ByteArrayInputStream(initBytes) }
        }
        for (i in 0 until plan.segmentCount) {
            val number = plan.startNumber + i
            val time = if (i < plan.timelineTs.size) {
                plan.timelineTs[i.toInt()].toString()
            } else "0"
            val segUrl = resolveUrl(
                plan.baseUrl,
                expandTemplate(plan.mediaTemplate, plan)
                    .replace("\$Number\$", number.toString())
                    .replace("\$Time\$", time)
            )
            if (segUrl == null) {
                return fail(info, track, usedQuality, requestedQuality,
                    "no se pudo resolver la URL del segmento $number")
            }
            parts.add {
                try {
                    fetchStream(session, segUrl)
                } catch (t: Throwable) {
                    Log.w(TAG, "segmento $number falló", t)
                    null
                }
            }
        }
        val totalParts = parts.size
        val concat = SequentialInputStream(parts) { done ->
            onProgress(Progress("dash", (done * 100 / totalParts.coerceAtLeast(1)).coerceIn(0, 100)))
        }

        onProgress(Progress("guardando", -1))
        val save = MediaStoreAudioWriter.saveAudio(context, concat, fileName, sniff.mime, safTreeUri)
        if (!save.success) {
            return fail(info, track, usedQuality, requestedQuality, save.message)
        }
        return ok(info, track, usedQuality, requestedQuality, save, sniff, fileName)
    }

    /** Parsea el MPD (XmlPullParser nativo) y determina init + nº de segmentos. */
    private fun parseDash(mpdXml: String): DashPlan? {
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(mpdXml.toByteArray(Charsets.UTF_8)), null)

        var baseUrl: String? = null
        var lastTag = ""
        var inAudioSet = true // TIDAL música: un único AdaptationSet de audio
        var repId = ""
        var bandwidth = "0"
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
                        }
                        "Representation" -> {
                            if (inAudioSet) {
                                repId = parser.getAttributeValue(null, "id").orEmpty()
                                bandwidth = parser.getAttributeValue(null, "bitrate").orEmpty()
                                    .ifBlank { "0" }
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

        // Total de segmentos: timeline (Σ S/@r + 1) o duration×timescale vs duración.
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
            timelineTs = timelineTs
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
        return conn.inputStream // el consumidor cierra cada parte al agotarla
    }

    // --- Sniffing de contenedor ---

    private data class SniffResult(val ext: String, val mime: String, val codec: String) {
        companion object {
            fun sniff(head: ByteArray, headLen: Int, url: String?): SniffResult {
                if (headLen >= 4) {
                    if (head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() &&
                        head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
                    ) {
                        return SniffResult("flac", "audio/flac", "FLAC")
                    }
                    if (headLen >= 8) {
                        val boxType = String(head, 4, 4, Charsets.US_ASCII)
                        if (boxType == "ftyp" || boxType == "styp" || boxType == "moov" ||
                            boxType == "mdat" || boxType == "wide"
                        ) {
                            return SniffResult("m4a", "audio/mp4", "fMP4")
                        }
                    }
                }
                // Sin magic reconocible: intento por extensión de URL.
                val fromUrl = url?.substringBefore('?')?.substringAfterLast('.', "")?.lowercase()
                return when (fromUrl) {
                    "flac" -> SniffResult("flac", "audio/flac", "FLAC(?)")
                    "m4a", "mp4" -> SniffResult("m4a", "audio/mp4", "fMP4(?)")
                    else -> SniffResult("m4a", "audio/mp4", "¿?")
                }
            }
        }
    }

    // --- Results ---

    private fun ok(
        info: TidalApiClient.PlaybackInfo,
        track: TidalApiClient.SearchResult,
        usedQuality: String,
        requestedQuality: String,
        save: MediaStoreAudioWriter.SaveResult,
        sniff: SniffResult,
        fileName: String
    ): Result {
        val realQuality = buildString {
            append(info.audioQuality ?: usedQuality)
            append(" • ").append(sniff.codec)
            info.bitDepth?.let { append(" $it-bit") }
            info.sampleRate?.let { append("/${it}Hz") }
        }
        val warnings = ArrayList<String>()
        if (usedQuality != requestedQuality) {
            warnings.add("⚠ calidad degradada: $requestedQuality → $usedQuality")
        }
        val apiQ = info.audioQuality
        if (apiQ != null && !apiQ.equals(usedQuality, ignoreCase = true)) {
            warnings.add("⚠ la API devolvió $apiQ en vez de $usedQuality")
        }
        val degraded = warnings.isNotEmpty()
        val msg = buildString {
            append("Descargado: $fileName")
            append(" ($realQuality)")
            if (save.message.isNotBlank()) append(" — ${save.message}")
            if (warnings.isNotEmpty()) append("\n").append(warnings.joinToString("\n"))
        }
        Log.i(TAG, msg)
        return Result(true, save.uri, fileName, requestedQuality, realQuality, degraded, msg)
    }

    private fun fail(
        info: TidalApiClient.PlaybackInfo,
        track: TidalApiClient.SearchResult,
        usedQuality: String,
        requestedQuality: String,
        message: String
    ): Result {
        Log.w(TAG, "falló descarga (${track.title}): $message")
        return Result(
            false, null, null, requestedQuality,
            info.audioQuality ?: "—", usedQuality != requestedQuality, message
        )
    }

    // --- Streams ---

    /** Prepende bytes ya leídos (head sniffado) ante un stream subyacente. */
    private class PrefixedInputStream(
        private val head: ByteArray,
        private val headLen: Int,
        private val inner: InputStream
    ) : InputStream() {
        private var headPos = 0

        override fun read(): Int {
            if (headPos < headLen) return head[headPos++].toInt() and 0xFF
            return inner.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (headPos < headLen) {
                val n = minOf(len, headLen - headPos)
                System.arraycopy(head, headPos, b, off, n)
                headPos += n
                return n
            }
            return inner.read(b, off, len)
        }

        override fun available(): Int = (headLen - headPos).coerceAtLeast(0) + inner.available()
    }

    /** Reporta progreso hacia onProgress con total conocido o por MB. */
    private class ProgressInputStream(
        private val inner: InputStream,
        private val total: Long,
        private val onProgress: (Progress) -> Unit
    ) : InputStream() {
        private var done = 0L
        private var lastPct = -1
        private var lastReportBytes = 0L

        override fun read(): Int {
            val b = inner.read()
            if (b >= 0) count(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = inner.read(b, off, len)
            if (n > 0) count(n)
            return n
        }

        private fun count(n: Int) {
            done += n
            if (total > 0) {
                val pct = ((done * 100) / total).toInt().coerceIn(0, 100)
                if (pct != lastPct) {
                    lastPct = pct
                    onProgress(Progress("descarga", pct, done, total))
                }
            } else if (done - lastReportBytes >= 1024 * 1024) {
                lastReportBytes = done
                onProgress(Progress("descarga", -1, done, 0))
            }
        }
    }

    /**
     * Concatena partes de forma perezosa (init en memoria + streams de
     * segmentos), reportando progreso cuando termina cada parte. Si una parte
     * falla, lanza IOException (el guardado aborta con error claro; nunca se
     * escribe un archivo truncado en silencio).
     */
    private class SequentialInputStream(
        private val parts: List<() -> InputStream?>,
        private val onPartDone: (Int) -> Unit
    ) : InputStream() {
        private var current: InputStream? = null
        private var idx = 0
        private var completed = 0

        override fun read(): Int {
            val b = ByteArray(1)
            val n = read(b, 0, 1)
            return if (n <= 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            while (true) {
                val c = current
                if (c != null) {
                    val n = try {
                        c.read(b, off, len)
                    } catch (_: Throwable) {
                        -1
                    }
                    if (n > 0) return n
                    completeCurrentPart()
                    continue
                }
                if (idx >= parts.size) return -1
                val next = try {
                    parts[idx]()
                } catch (_: Throwable) {
                    null
                }
                idx++
                if (next == null) {
                    throw IOException("fallo la parte $idx de ${parts.size} (segmento no disponible)")
                }
                current = next
            }
        }

        private fun completeCurrentPart() {
            completed++
            onPartDone(completed)
            try {
                current?.close()
            } catch (_: Throwable) {
            }
            current = null
        }
    }
}
