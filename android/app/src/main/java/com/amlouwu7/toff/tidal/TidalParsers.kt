package com.amlouwu7.toff.tidal

import org.json.JSONObject

/**
 * Parseo puro de respuestas TIDAL (sin dependencias de Android), separado de
 * TidalApiClient para poder probarse de forma aislada con org.json real.
 *
 * Cubre las estructuras reales de la API v1 observadas en dispositivo:
 * - Búsqueda (/v1/search/tracks): items = tracks PELADOS.
 * - Playlist (/v1/playlists/{uuid}/items): items = envoltorios
 *   { "item": { ...track... }, "type": "track" } → se desenvuelven solos.
 * - Track individual (/v1/tracks/{id}): objeto track directo.
 */
object TidalParsers {

    data class ParsedTrack(
        val trackId: Long,
        val title: String,
        val artist: String,
        val album: String,
        val durationSec: Int,
        val coverUrl: String?
    )

    private const val IMAGES_BASE = "https://resources.tidal.com/images"

    private val UUID_RE =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    // tidal.com/(browse/)track/{id} con /u final, slash final y query params.
    private val TRACK_URL_RE =
        Regex("tidal\\.com/(?:browse/)?track/(\\d+)(?:/u)?(?:[?#].*)?", RegexOption.IGNORE_CASE)

    // tidal.com/(browse/)playlist/{uuid} con /u final y query params opcionales.
    private val PLAYLIST_URL_RE =
        Regex(
            "tidal\\.com/(?:browse/)?playlist/" +
                "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})" +
                "(?:/u)?(?:[?#].*)?",
            RegexOption.IGNORE_CASE
        )

    /**
     * ID de pista SIEMPRE desde una URL tidal.com/(browse/)track/{id}[/u].
     * Los números sueltos NO se convierten en ID (no romper búsquedas tipo
     * "1999"). null si no es URL de track.
     */
    fun extractTrackId(input: String): String? {
        val s = input.trim()
        TRACK_URL_RE.find(s)?.let { return it.groupValues[1] }
        return null
    }

    /**
     * UUID de playlist desde URL tidal.com/(browse/)playlist/{uuid}[/u][?query]
     * o desde un UUID pelado. null si es texto normal.
     */
    fun extractPlaylistUuid(input: String): String? {
        val s = input.trim()
        PLAYLIST_URL_RE.find(s)?.let { return it.groupValues[1] }
        if (UUID_RE.matches(s)) return s
        return null
    }

    /**
     * Parsea un track de search (pelado), playlist (envuelto en
     * {item,type}) o track individual (pelado). null si:
     * - el tipo declarado es distinto de "track" (p. ej. video), o
     * - allowStreaming viene EXPLÍCITAMENTE en false (si el campo falta, se
     *   acepta: no exigir opcionales descarta pistas válidas), o
     * - no hay id > 0.
     */
    fun parseTrackItem(raw: JSONObject?): ParsedTrack? {
        var o = raw ?: return null

        // type del envoltorio de playlist (o del objeto directo si lo trajera).
        val type = o.optString("type").ifBlank { null }
        if (type != null && !type.equals("track", ignoreCase = true)) return null
        // Desenvolver el envoltorio de playlist si existe.
        o.optJSONObject("item")?.let { o = it }

        if (o.has("allowStreaming") && !o.optBoolean("allowStreaming")) return null

        val id = o.optLong("id")
        if (id <= 0L) return null

        val title = extractName(o.opt("title")).ifBlank { "Track $id" }
        val artist = extractArtist(o)
        val album = extractName(o.optJSONObject("album")?.opt("title"))
        val coverId = o.optJSONObject("album")?.optString("cover").orEmpty()
        val coverUrl = if (coverId.isNotBlank()) {
            "$IMAGES_BASE/${coverId.replace('/', '-')}/640x640.jpg"
        } else null

        return ParsedTrack(
            trackId = id,
            title = title,
            artist = artist,
            album = album,
            durationSec = o.optInt("duration", 0),
            coverUrl = coverUrl
        )
    }

    /**
     * Artista limpio: 1) arreglo "artists" (contribuyentes) unido con ", ",
     * 2) objeto "artist" → su "name", 3) string plano de "artist" SOLO si no
     * empieza por "{" (nunca imprimir JSON crudo).
     */
    fun extractArtist(o: JSONObject): String {
        val arr = o.optJSONArray("artists")
        if (arr != null && arr.length() > 0) {
            val names = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val n = extractName(arr.optJSONObject(i)?.opt("name"))
                if (n.isNotBlank()) names.add(n)
            }
            if (names.isNotEmpty()) return names.joinToString(", ")
        }
        val artistObj = o.optJSONObject("artist")
        if (artistObj != null) {
            val n = extractName(artistObj.opt("name"))
            if (n.isNotBlank()) return n
        }
        val raw = o.opt("artist")
        val plain = if (raw is String) raw.trim() else ""
        return if (plain.startsWith("{") || plain.startsWith("[")) "" else plain
    }

    // --- Filtrado Atmos/AAC y cascada FLAC-only (puros, testeables) ---

    /**
     * audioMode Atmos/spatial (DOLBY_ATMOS, SONY_360RA, AC-4, …) → no es
     * estéreo FLAC y debe descartarse. STEREO/MONO/ausente → false.
     */
    fun isAtmosOrSpatial(audioMode: String?): Boolean {
        if (audioMode.isNullOrBlank()) return false
        val m = audioMode.uppercase()
        return m.contains("ATMOS") || m.contains("360") || m.contains("SPATIAL") ||
            m.contains("AC4") || m.contains("AC-4")
    }

    /** ¿El string de codecs DASH indica FLAC? */
    fun codecsLooksFlac(codecs: String?): Boolean {
        if (codecs.isNullOrBlank()) return false
        return codecs.lowercase().contains("flac")
    }

    /** ¿Codec DASH conocido NO-FLAC (AAC/mp4a, AC-4, EC-3, MHA1, ALAC, …)? */
    fun codecsKnownNonFlac(codecs: String?): Boolean {
        if (codecs.isNullOrBlank()) return false
        val c = codecs.lowercase().replace(".", "").replace("-", "")
        val nonFlac = listOf("mp4a", "ac4", "ac3", "ec3", "mha1", "alac", "opus", "vorbis", "mp3")
        return nonFlac.any { c.contains(it) }
    }

    /**
     * Cascada FLAC-only: el tier pedido con fallback a LOSSLESS (el piso
     * FLAC). AAC (HIGH/LOW) está prohibido → se mapea al piso LOSSLESS.
     * HI_RES_LOSSLESS → [HI_RES_LOSSLESS, LOSSLESS].
     */
    fun flacCascadeFor(requestedQuality: String): List<String> = when (requestedQuality) {
        "HI_RES_LOSSLESS" -> listOf("HI_RES_LOSSLESS", "LOSSLESS")
        else -> listOf("LOSSLESS")
    }

    /**
     * Extrae un nombre legible de cualquier valor JSON. Nunca devuelve JSON
     * crudo: objetos/arrays con "name"/"title" se resuelven a ese campo, y un
     * string que empiece por "{" o "[" se reparsea para extraerlo.
     */
    fun extractName(value: Any?): String {
        return when (value) {
            null -> ""
            is JSONObject ->
                extractName(value.opt("name")).ifBlank { extractName(value.opt("title")) }
            is org.json.JSONArray -> {
                val parts = ArrayList<String>(value.length())
                for (i in 0 until value.length()) {
                    val n = extractName(value.opt(i))
                    if (n.isNotBlank()) parts.add(n)
                }
                parts.joinToString(", ")
            }
            is String -> {
                val s = value.trim()
                if (s.startsWith("{") || s.startsWith("[")) {
                    try {
                        extractName(JSONObject(s))
                    } catch (_: Throwable) {
                        try {
                            extractName(org.json.JSONArray(s))
                        } catch (_: Throwable) {
                            ""
                        }
                    }
                } else {
                    s
                }
            }
            else -> value.toString()
        }
    }
}
