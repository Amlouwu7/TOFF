package com.amlouwu7.toff.tidal

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Cliente de la API TIDAL en Kotlin nativo (Fase 2), con la misma superficie
 * que usaba tidal-dl-runner.py:
 *
 * - Búsqueda: GET https://api.tidal.com/v1/search/tracks?query=…&limit=…&countryCode=…
 * - Reproducción/descarga: GET https://api.tidal.com/v1/tracks/{id}/playbackinfopostpaywall
 *      ?audioquality={HI_RES_LOSSLESS|LOSSLESS|HIGH|LOW}&playbackmode=STREAM
 *       &assetpresentation=FULL&countryCode=…
 *
 * Autenticación: cabecera "Authorization: Bearer {token}" (idéntico al script).
 * Sin dependencias nuevas: HttpURLConnection + org.json (nativos de Android).
 */
class TidalApiClient {

    companion object {
        private const val TAG = "TidalApi"
        private const val API_BASE = "https://api.tidal.com/v1"
        private const val USER_AGENT = "Mozilla/5.0"
    }

    /** Último error de red/API (para mostrarlo en la UI). */
    @Volatile var lastError: String? = null
        private set

    /** Código HTTP del último request (0 = sin request / fallo de red). */
    @Volatile var lastHttpCode: Int = 0
        private set

    data class SearchResult(
        val trackId: Long,
        val title: String,
        val artist: String,
        val album: String,
        val durationSec: Int,
        val coverUrl: String?,
        val allowStreaming: Boolean
    )

    /**
     * Información de playback devuelta por playbackinfopostpaywall.
     * [manifestRaw] llega tal cual: Base64 (application/vnd.tidal.bts) o XML
     * (application/dash+xml). Los campos de calidad son los REALES que entrega
     * la API (bitDepth/sampleRate/audioQuality); nunca se inventan.
     */
    data class PlaybackInfo(
        val trackId: Long,
        val manifestMimeType: String,
        val manifestRaw: String,
        val manifestHash: String?,
        val audioQuality: String?,
        val audioMode: String?,
        val bitDepth: Int?,
        val sampleRate: Int?,
        /** Códec declarado por la API (puede venir ausente; se deriva del manifest). */
        val codec: String?
    )

    /**
     * Busca canciones por texto. Devuelve lista vacía + [lastError] en fallo.
     */
    fun searchTracks(
        session: TidalAuthManager.Session,
        query: String,
        limit: Int = 20
    ): List<SearchResult> {
        lastError = null
        lastHttpCode = 0
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$API_BASE/search/tracks?query=$q&limit=$limit" +
            "&countryCode=${session.countryCode}"
        val json = getJson(url, session) ?: return emptyList()
        val items = json.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<SearchResult>(items.length())
        for (i in 0 until items.length()) {
            toSearchResult(TidalParsers.parseTrackItem(items.optJSONObject(i)))
                ?.let { out.add(it) }
        }
        Log.i(TAG, "searchTracks('$query'): ${out.size} resultados")
        return out
    }

    /**
     * Búsqueda cruda de candidatas FLAC (para el flujo de alternativa cuando
     * el track original no entrega .flac). Mismo endpoint que [searchTracks]
     * pero parsea a [TidalParsers.FlacCandidate] (incluye audioMode y
     * mediaMetadata.tags de forma defensiva) para que
     * [TidalParsers.rankFlacAlternatives] filtre y ordene.
     */
    fun searchFlacCandidates(
        session: TidalAuthManager.Session,
        query: String,
        limit: Int = 15
    ): List<TidalParsers.FlacCandidate> {
        lastError = null
        lastHttpCode = 0
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$API_BASE/search/tracks?query=$q&limit=$limit" +
            "&countryCode=${session.countryCode}"
        val json = getJson(url, session) ?: return emptyList()
        val items = json.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<TidalParsers.FlacCandidate>(items.length())
        for (i in 0 until items.length()) {
            TidalParsers.parseFlacCandidate(items.optJSONObject(i))?.let { out.add(it) }
        }
        Log.i(TAG, "searchFlacCandidates('$query'): ${out.size} candidatas")
        return out
    }

    /**
     * Pista individual por ID (desde URL tidal.com/(browse/)track/{id}[/u]).
     * GET /v1/tracks/{id}?countryCode=… devuelve el objeto track directo.
     * Devuelve 0 o 1 resultados; en fallo, [lastError] con el detalle real.
     */
    fun fetchTrackById(
        session: TidalAuthManager.Session,
        trackId: Long
    ): List<SearchResult> {
        lastError = null
        lastHttpCode = 0
        val url = "$API_BASE/tracks/$trackId?countryCode=${session.countryCode}"
        val json = getJson(url, session) ?: return emptyList()
        return try {
            val parsed = TidalParsers.parseTrackItem(json)
            val sr = toSearchResult(parsed)
            if (sr == null) {
                lastError = "Track $trackId no parseable (HTTP $lastHttpCode, " +
                    "claves: ${jsonKeys(json)})"
                emptyList()
            } else {
                listOf(sr)
            }
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            emptyList()
        }
    }

    /**
     * Pistas de una playlist por UUID, con paginación limit/offset hasta
     * totalNumberOfItems o página vacía (mismos parámetros que
     * tidal-dl-runner.py). Los elementos vienen envueltos como
     * { "item": {...track...}, "type": "track" } y se desenvuelven en
     * [TidalParsers.parseTrackItem].
     *
     * Si tras parsear queda 0, [lastError] lleva el diagnóstico REAL
     * (HTTP, totalNumberOfItems, items vistos, descartadas, claves del primer
     * elemento y primer error de parseo) en vez de un simple "sin pistas".
     */
    fun fetchPlaylistTracks(
        session: TidalAuthManager.Session,
        playlistUuid: String,
        maxItems: Int = 2000
    ): List<SearchResult> {
        lastError = null
        lastHttpCode = 0
        val out = ArrayList<SearchResult>()
        var offset = 0
        var itemsSeen = 0
        var discarded = 0
        var totalSeen = -1
        var firstItemKeys = ""
        var firstParseError: String? = null
        try {
            while (offset < maxItems) {
                val url = "$API_BASE/playlists/$playlistUuid/items" +
                    "?countryCode=${session.countryCode}&limit=100&offset=$offset"
                val json = getJson(url, session)
                if (json == null) break // getJson ya registró lastError/lastHttpCode
                if (totalSeen < 0) totalSeen = json.optInt("totalNumberOfItems", -1)
                val items = json.optJSONArray("items") ?: break
                val batchCount = items.length()
                if (batchCount == 0) break
                for (i in 0 until batchCount) {
                    val raw = items.optJSONObject(i)
                    if (raw == null) {
                        discarded++
                        continue
                    }
                    if (firstItemKeys.isEmpty()) firstItemKeys = jsonKeys(raw)
                    itemsSeen++
                    try {
                        val sr = toSearchResult(TidalParsers.parseTrackItem(raw))
                        if (sr != null) out.add(sr) else discarded++
                    } catch (t: Throwable) {
                        discarded++
                        if (firstParseError == null) {
                            firstParseError = "${t.javaClass.simpleName}: ${t.message}"
                        }
                    }
                    if (out.size >= maxItems) break
                }
                offset += batchCount
                if (batchCount < 100) break
                if (totalSeen > 0 && offset >= totalSeen) break
            }
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "fetchPlaylistTracks falló", t)
        }
        if (out.isEmpty()) {
            val detail = buildString {
                append("Playlist sin pistas parseables")
                append(": HTTP=$lastHttpCode")
                append(", totalNumberOfItems=$totalSeen")
                append(", itemsVistos=$itemsSeen")
                append(", parseadas=0")
                append(", descartadas=$discarded")
                if (firstItemKeys.isNotEmpty()) append(", clavesPrimerItem=[$firstItemKeys]")
                if (firstParseError != null) append(", primerErrorParseo=$firstParseError")
                if (lastError != null) append(", ultimoError=($lastError)")
            }
            lastError = detail
            Log.w(TAG, detail)
        } else {
            Log.i(TAG, "fetchPlaylistTracks($playlistUuid): ${out.size} pistas")
        }
        return out
    }

    private fun jsonKeys(o: org.json.JSONObject): String {
        return try {
            val it = o.keys()
            val sb = StringBuilder()
            while (it.hasNext()) sb.append(it.next()).append(",")
            sb.toString().trimEnd(',')
        } catch (_: Throwable) {
            "?"
        }
    }

    private fun toSearchResult(p: TidalParsers.ParsedTrack?): SearchResult? {
        p ?: return null
        return SearchResult(
            trackId = p.trackId,
            title = p.title,
            artist = p.artist.ifBlank { "Desconocido" },
            album = p.album,
            durationSec = p.durationSec,
            coverUrl = p.coverUrl,
            allowStreaming = true
        )
    }

    /**
     * Solicita playbackinfopostpaywall con la calidad pedida.
     * @return null + [lastError] si la API rechaza la calidad o falla la red.
     */
    fun getPlaybackInfo(
        session: TidalAuthManager.Session,
        trackId: Long,
        audioQuality: String
    ): PlaybackInfo? {
        lastError = null
        val url = "$API_BASE/tracks/$trackId/playbackinfopostpaywall" +
            "?audioquality=$audioQuality" +
            "&playbackmode=STREAM" +
            "&assetpresentation=FULL" +
            "&countryCode=${session.countryCode}"
        val json = getJson(url, session) ?: return null
        val manifest = json.optString("manifest")
        if (manifest.isBlank()) {
            lastError = "API sin manifest (respuesta: ${json.toString().take(200)})"
            return null
        }
        var mime = json.optString("manifestMimeType")
        if (mime.isBlank()) {
            // Sniff si el campo no viene: Base64 JSON (.bts) vs XML (DASH).
            mime = sniffMime(manifest)
        }
        val info = PlaybackInfo(
            trackId = trackId,
            manifestMimeType = mime,
            manifestRaw = manifest,
            manifestHash = json.optString("manifestHash").ifBlank { null },
            audioQuality = json.optString("audioQuality").ifBlank { audioQuality },
            audioMode = json.optString("audioMode").ifBlank { null },
            bitDepth = json.optInt("bitDepth", 0).takeIf { it > 0 },
            sampleRate = json.optInt("sampleRate", 0).takeIf { it > 0 },
            codec = json.optString("codec").ifBlank { null }
        )
        Log.i(
            TAG,
            "playbackInfo(track=$trackId, q=$audioQuality): mime=${info.manifestMimeType} " +
                "realQ=${info.audioQuality} ${info.bitDepth ?: "?"}-bit ${info.sampleRate ?: "?"}Hz"
        )
        return info
    }

    private fun sniffMime(manifestB64: String): String {
        return try {
            val head = String(
                android.util.Base64.decode(manifestB64, android.util.Base64.DEFAULT)
                    .copyOfRange(0, 64),
                Charsets.UTF_8
            ).trimStart()
            if (head.startsWith("{")) "application/vnd.tidal.bts" else "application/dash+xml"
        } catch (_: Throwable) {
            "application/vnd.tidal.bts"
        }
    }

    private fun getJson(url: String, session: TidalAuthManager.Session): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openWithRedirects(url, session)
            val code = conn.responseCode
            lastHttpCode = code
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            when {
                code in 200..299 -> JSONObject(body)
                code == 401 || code == 403 -> {
                    lastError = "HTTP $code (token inválido/expirado o calidad no disponible)"
                    null
                }
                else -> {
                    lastError = "HTTP $code: ${body.take(200)}"
                    null
                }
            }
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "getJson falló ($url)", t)
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Abre la URL siguiendo redirecciones manuales (http<->https entre hosts). */
    internal fun openWithRedirects(
        url: String,
        session: TidalAuthManager.Session,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpURLConnection {
        var current = url
        var conn: HttpURLConnection? = null
        repeat(6) {
            conn?.disconnect()
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", USER_AGENT)
            c.setRequestProperty("Accept", "*/*")
            if (session.accessToken.isNotBlank()) {
                c.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
            }
            extraHeaders.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.connect()
            val code = c.responseCode
            conn = c
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                if (loc.isNullOrBlank()) return c
                current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
            } else {
                return c
            }
        }
        return conn ?: throw IllegalStateException("demasiadas redirecciones")
    }
}
