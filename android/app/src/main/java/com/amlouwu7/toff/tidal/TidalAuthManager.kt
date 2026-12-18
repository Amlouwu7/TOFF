package com.amlouwu7.toff.tidal

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Autenticación TIDAL nativa en Kotlin (Fase 2) — cero Python/tiddl/su.
 *
 * - OAuth 2.0 PKCE (S256) contra https://login.tidal.com/authorize y
 *   https://auth.tidal.com/v1/oauth2/token (mismos parámetros que usaba
 *   tidal-dl-runner.py: appMode=ANDROID, client_unique_key, lang=en).
 * - Refresh automático de token (grant_type=refresh_token).
 * - Almacenamiento cifrado: AES-GCM 256 con clave no extraíble de Android
 *   Keystore sobre almacenamiento privado (SharedPreferences). Sin
 *   client_secret (PKCE no lo requiere); el client_id es configurable desde
 *   la UI (por defecto el client_id público de Android que ya usaba tiddl).
 * - Importación compatible con tiddl: auth.json {token, refresh_token,
 *   expires_at, user_id, country_code} (v2) o {"auth":{...}} (v3), para poder
 *   probar de inmediato sin bloquearse por el redirect_uri.
 */
class TidalAuthManager(private val context: Context) {

    init {
        SecureSessionStore.init(context)
    }

    data class Session(
        val accessToken: String,
        val refreshToken: String?,
        val expiresAtSec: Long,
        val userId: String,
        val countryCode: String,
        val clientId: String,
        val clientUniqueKey: String
    ) {
        fun isExpired(nowSec: Long = System.currentTimeMillis() / 1000L): Boolean =
            nowSec >= expiresAtSec - 60

        fun isValid(): Boolean = accessToken.isNotBlank()

        fun expiresInSeconds(nowSec: Long = System.currentTimeMillis() / 1000L): Long =
            (expiresAtSec - nowSec).coerceAtLeast(0L)
    }

    data class PendingLogin(
        val codeVerifier: String,
        val codeChallenge: String,
        val clientUniqueKey: String,
        val authUrl: String,
        val redirectUri: String
    )

    companion object {
        private const val TAG = "TidalAuth"

        /**
         * client_id público de Android de TIDAL (el mismo que usaba tiddl; PKCE
         * no requiere client_secret). Configurable desde la UI.
         */
        const val DEFAULT_CLIENT_ID = "km8T1xS355y7dd3H"
        const val DEFAULT_REDIRECT_URI = "https://tidal.com/android/login/auth"

        private const val AUTHORIZE_URL = "https://login.tidal.com/authorize"
        private const val TOKEN_URL = "https://auth.tidal.com/v1/oauth2/token"
        private const val USER_AGENT = "Mozilla/5.0"
    }

    // --- PKCE ---

    fun beginPkceLogin(
        clientId: String = DEFAULT_CLIENT_ID,
        redirectUri: String = DEFAULT_REDIRECT_URI
    ): PendingLogin {
        val verifier = randomUrlSafe(48)
        val challenge = sha256Base64Url(verifier)
        val cuk = randomHex(8)
        val query = "response_type=code" +
            "&redirect_uri=" + urlEncode(redirectUri) +
            "&client_id=" + urlEncode(clientId) +
            "&lang=en" +
            "&appMode=ANDROID" +
            "&client_unique_key=" + cuk +
            "&code_challenge_method=S256" +
            "&code_challenge=" + challenge
        val authUrl = "$AUTHORIZE_URL?$query"
        Log.i(TAG, "PKCE iniciado (challenge=${challenge.take(8)}…)")
        return PendingLogin(verifier, challenge, cuk, authUrl, redirectUri)
    }

    /**
     * Completa el login intercambiando el `code` por tokens. Acepta la URL
     * completa de redirect (…?code=…) o el code pelado, igual que el flujo de
     * tiddl (el usuario pega la URL tras iniciar sesión en el navegador).
     */
    fun completePkceLogin(
        pending: PendingLogin,
        codeOrRedirectUrl: String,
        clientId: String = DEFAULT_CLIENT_ID
    ): Session? {
        val code = extractCode(codeOrRedirectUrl)
        if (code.isNullOrBlank()) {
            Log.w(TAG, "completePkceLogin: no se encontró 'code=' en la URL pegada")
            return null
        }
        val form = "client_id=" + urlEncode(clientId) +
            "&grant_type=authorization_code" +
            "&code=" + urlEncode(code) +
            "&redirect_uri=" + urlEncode(pending.redirectUri) +
            "&code_verifier=" + urlEncode(pending.codeVerifier) +
            "&client_unique_key=" + urlEncode(pending.clientUniqueKey)
        val json = postTokenForm(form) ?: return null
        val session = sessionFromTokenResponse(json, clientId, pending.clientUniqueKey)
        if (session != null) saveSession(session)
        return session
    }

    /** Refresh automático (grant_type=refresh_token). null si falla. */
    fun refresh(session: Session): Session? {
        val rt = session.refreshToken
        if (rt.isNullOrBlank()) return null
        val form = "client_id=" + urlEncode(session.clientId) +
            "&grant_type=refresh_token" +
            "&refresh_token=" + urlEncode(rt) +
            "&client_unique_key=" + urlEncode(session.clientUniqueKey)
        val json = postTokenForm(form) ?: return null
        val refreshed = sessionFromTokenResponse(json, session.clientId, session.clientUniqueKey)
            ?: return null
        return refreshed.copy(
            userId = refreshed.userId.ifBlank { session.userId },
            countryCode = refreshed.countryCode.ifBlank { session.countryCode }
        )
    }

    /**
     * Sesión válida con auto-refresh si expiró; null si no hay sesión o el
     * refresh falla (en ese caso la UI debe volver a login/importar).
     */
    fun validSession(): Session? {
        val s = loadSession() ?: return null
        if (!s.isExpired()) return s
        Log.i(TAG, "token expirado; intentando refresh…")
        val refreshed = refresh(s)
        if (refreshed == null) {
            Log.w(TAG, "refresh falló; se requiere re-autenticación")
            return null
        }
        saveSession(refreshed)
        return refreshed
    }

    // --- Import/export compatible con tiddl ---

    /**
     * Importa una sesión en formato tiddl:
     * v2 auth.json: {token, refresh_token, expires_at, user_id, country_code}
     * v3 tiddl.json: {"auth": {token, refresh_token, expires|expires_at, …}}
     * `expires_at` en segundos epoch (se toleran milisegundos).
     */
    fun importAuthJson(content: String, clientId: String = DEFAULT_CLIENT_ID): Session? {
        return try {
            val root = JSONObject(content)
            val o = if (root.has("auth") && root.optJSONObject("auth") != null) {
                root.getJSONObject("auth")
            } else {
                root
            }
            val token = o.optString("token").ifBlank { o.optString("access_token") }
            if (token.isBlank()) {
                Log.w(TAG, "importAuthJson: sin 'token'")
                return null
            }
            val refreshToken = o.optString("refresh_token").ifBlank { o.optString("refreshToken") }
                .ifBlank { null }
            var expiresAt = o.optLong("expires_at").takeIf { it > 0L }
                ?: o.optLong("expires").takeIf { it > 0L }
                ?: 0L
            if (expiresAt in 1 until 1_000_000_000_000L) {
                // milisegundos → segundos
                expiresAt /= 1000L
            }
            if (expiresAt <= 0L) {
                // Sin expiración known: asumo el expires_in típico (24 h).
                expiresAt = System.currentTimeMillis() / 1000L + 86400L
            }
            var userId = o.optString("user_id").ifBlank { o.optString("userId") }
            var countryCode = o.optString("country_code").ifBlank { o.optString("countryCode") }
            if (countryCode.isBlank()) countryCode = jwtClaim(token, "cc").orEmpty()
            if (userId.isBlank()) userId = jwtClaim(token, "uid").orEmpty()
            if (countryCode.isBlank()) countryCode = "US"

            val session = Session(
                accessToken = token,
                refreshToken = refreshToken,
                expiresAtSec = expiresAt,
                userId = userId,
                countryCode = countryCode,
                clientId = clientId,
                clientUniqueKey = randomHex(8)
            )
            saveSession(session)
            Log.i(TAG, "importAuthJson OK (user=${session.userId}, cc=${session.countryCode})")
            session
        } catch (t: Throwable) {
            Log.w(TAG, "importAuthJson falló", t)
            null
        }
    }

    fun exportAuthJson(session: Session): String {
        val o = JSONObject()
        o.put("token", session.accessToken)
        session.refreshToken?.let { o.put("refresh_token", it) }
        o.put("expires_at", session.expiresAtSec)
        o.put("user_id", session.userId)
        o.put("country_code", session.countryCode)
        return o.toString(2)
    }

    // --- Persistencia cifrada ---

    fun loadSession(): Session? = SecureSessionStore.decrypt()?.let { blob ->
        try {
            val o = JSONObject(blob)
            Session(
                accessToken = o.optString("access_token"),
                refreshToken = o.optString("refresh_token").ifBlank { null },
                expiresAtSec = o.optLong("expires_at"),
                userId = o.optString("user_id"),
                countryCode = o.optString("country_code"),
                clientId = o.optString("client_id", DEFAULT_CLIENT_ID),
                clientUniqueKey = o.optString("client_unique_key", "")
            ).takeIf { it.isValid() }
        } catch (_: Throwable) {
            null
        }
    }

    fun saveSession(session: Session) {
        val o = JSONObject()
        o.put("access_token", session.accessToken)
        session.refreshToken?.let { o.put("refresh_token", it) }
        o.put("expires_at", session.expiresAtSec)
        o.put("user_id", session.userId)
        o.put("country_code", session.countryCode)
        o.put("client_id", session.clientId)
        o.put("client_unique_key", session.clientUniqueKey)
        SecureSessionStore.encrypt(o.toString())
    }

    fun clearSession() {
        SecureSessionStore.clear()
        Log.i(TAG, "sesión eliminada")
    }

    fun hasSession(): Boolean = loadSession() != null

    // --- HTTP / helpers ---

    private fun sessionFromTokenResponse(json: JSONObject, clientId: String, cuk: String): Session? {
        val token = json.optString("access_token")
        if (token.isBlank()) {
            Log.w(TAG, "token exchange sin access_token: $json")
            return null
        }
        val refreshToken = json.optString("refresh_token").ifBlank { null }
        val expiresIn = json.optLong("expires_in", 86400L).coerceAtLeast(60L)
        val expiresAt = System.currentTimeMillis() / 1000L + expiresIn
        var userId = json.optString("user_id")
        if (userId.isBlank()) userId = json.optJSONObject("user")?.optString("userId").orEmpty()
        if (userId.isBlank()) userId = jwtClaim(token, "uid").orEmpty()
        var countryCode = json.optJSONObject("user")?.optString("countryCode").orEmpty()
        if (countryCode.isBlank()) countryCode = jwtClaim(token, "cc").orEmpty()
        if (countryCode.isBlank()) countryCode = "US"
        Log.i(TAG, "sesión obtenida (user=$userId, cc=$countryCode, exp=${expiresIn}s)")
        return Session(token, refreshToken, expiresAt, userId, countryCode, clientId, cuk)
    }

    private fun postTokenForm(form: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(TOKEN_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(form) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                Log.w(TAG, "token HTTP $code: ${body.take(300)}")
                return null
            }
            JSONObject(body)
        } catch (t: Throwable) {
            Log.w(TAG, "postTokenForm falló", t)
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractCode(urlOrCode: String): String? {
        val s = urlOrCode.trim()
        if (!s.startsWith("http")) return s.ifBlank { null }
        return try {
            val query = URL(s).query ?: return null
            query.split("&")
                .firstOrNull { it.startsWith("code=") }
                ?.substringAfter("code=")
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        } catch (_: Throwable) {
            null
        }
    }

    private fun jwtClaim(token: String, claim: String): String? {
        return try {
            val parts = token.split(".")
            if (parts.size < 2) return null
            var seg = parts[1]
            seg += "=".repeat((4 - seg.length % 4) % 4)
            val payload = String(Base64.decode(seg, Base64.URL_SAFE), Charsets.UTF_8)
            JSONObject(payload).optString(claim).ifBlank { null }
        } catch (_: Throwable) {
            null
        }
    }

    private fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun randomUrlSafe(bytes: Int): String {
        val b = ByteArray(bytes)
        SecureRandom().nextBytes(b)
        return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun randomHex(n: Int): String {
        val b = ByteArray(n)
        SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun urlEncode(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8")
}

/**
 * Almacenamiento cifrado: AES-GCM 256 con clave generada en Android Keystore
 * (no extraíble) sobre SharedPreferences privadas. Blob = Base64(IV 12B || ciphertext).
 */
private object SecureSessionStore {

    private const val TAG = "TidalAuth"
    private const val PREFS = "toff_tidal_prefs"
    private const val KEY_ALIAS = "toff_tidal_session_key"
    private const val BLOB_FIELD = "session_blob"
    private const val KEYSTORE = "AndroidKeyStore"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private var cachedContext: Context? = null
    internal fun init(context: Context) {
        cachedContext = context.applicationContext
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    internal fun encrypt(plaintext: String) {
        val ctx = cachedContext ?: return
        try {
            val iv = ByteArray(12)
            SecureRandom().nextBytes(iv)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(128, iv))
            }
            val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val blob = Base64.encodeToString(iv + ct, Base64.NO_WRAP)
            prefs(ctx).edit().putString(BLOB_FIELD, blob).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "encrypt falló", t)
        }
    }

    internal fun decrypt(): String? {
        val ctx = cachedContext ?: return null
        return try {
            val b64 = prefs(ctx).getString(BLOB_FIELD, null) ?: return null
            val raw = Base64.decode(b64, Base64.NO_WRAP)
            if (raw.size <= 12) return null
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            }
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (t: Throwable) {
            Log.w(TAG, "decrypt falló", t)
            null
        }
    }

    internal fun clear() {
        cachedContext?.let { prefs(it).edit().remove(BLOB_FIELD).apply() }
    }
}
