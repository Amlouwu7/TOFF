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
        private const val IMAGES_BASE = "https://resources.tidal.com/images"
    }

    /** Último error de red/API (para mostrarlo en la UI). */
    @Volatile var lastError: String? = null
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
        val sampleRate: Int?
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
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$API_BASE/search/tracks?query=$q&limit=$limit" +
            "&countryCode=${session.countryCode}"
        val json = getJson(url, session) ?: return emptyList()
        val items = json.optJSONArray("items") ?: return emptyList()
        val out = ArrayList<SearchResult>(items.length())
        for (i in 0 until items.length()) {
            val it = items.optJSONObject(i) ?: continue
            if (!it.optBoolean("allowStreaming", false)) continue
            val id = it.optLong("id")
            if (id <= 0L) continue
            val title = it.optString("title").orEmpty()
            val artist = it.optString("artist").orEmpty().ifBlank {
                // Algunos dispositivos devuelven "artists" (contribuyentes).
                val artists = it.optJSONArray("artists")
                if (artists != null && artists.length() > 0) {
                    artists.optJSONObject(0)?.optString("name").orEmpty()
                } else ""
            }
            val album = it.optJSONObject("album")
            val albumTitle = album?.optString("title").orEmpty()
            val coverId = album?.optString("cover").orEmpty()
            val coverUrl = if (coverId.isNotBlank()) {
                "$IMAGES_BASE/${coverId.replace('/', '-')}/640x640.jpg"
            } else null
            out.add(
                SearchResult(
                    trackId = id,
                    title = title.ifBlank { "Track $id" },
                    artist = artist.ifBlank { "Desconocido" },
                    album = albumTitle,
                    durationSec = it.optInt("duration", 0),
                    coverUrl = coverUrl,
                    allowStreaming = true
                )
            )
        }
        Log.i(TAG, "searchTracks('$query'): ${out.size} resultados")
        return out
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
            sampleRate = json.optInt("sampleRate", 0).takeIf { it > 0 }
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
