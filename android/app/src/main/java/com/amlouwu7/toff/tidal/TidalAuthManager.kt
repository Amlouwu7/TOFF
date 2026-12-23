package com.amlouwu7.toff.tidal

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Resultado de una operación de autenticación:
 * - [session] != null y [error] == null → éxito.
 * - [session] == null y [error] == null → "sin sesión" (estado normal, no error).
 * - [session] == null y [error] != null → fallo con el MOTIVO EXACTO
 *   (clase de excepción + mensaje). Nunca se imprimen tokens.
 */
data class AuthOutcome(val session: TidalAuthManager.Session?, val error: String?) {
    val ok: Boolean get() = session != null && error == null
}

/**
 * Autenticación TIDAL nativa en Kotlin (Fase 2) — cero Python/tiddl/su.
 *
 * - OAuth 2.0 PKCE (S256) contra https://login.tidal.com/authorize y
 *   https://auth.tidal.com/v1/oauth2/token (mismos parámetros que usaba
 *   tidal-dl-runner.py: appMode=ANDROID, client_unique_key, lang=en).
 * - Refresh automático de token (grant_type=refresh_token).
 * - Almacenamiento cifrado: AES-GCM 256 con clave de Android Keystore sobre
 *   SharedPreferences privadas, con commit() síncrono y VERIFICACIÓN DE
 *   ROUNDTRIP (save → load → comparar) antes de reportar éxito. Los fallos de
 *   Keystore/cifrado se propagan con clase+mensaje exactos (ya no hay catches
 *   silenciosos que los conviertan en null) y rotación automática de clave
 *   ante claves viejas/corruptas del alias.
 * - Importación compatible con tiddl: auth.json {token, refresh_token,
 *   expires_at, user_id, country_code} (v2) o {"auth":{...}} (v3).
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

    /** Motivo del último error de token (intercambio/refresh), sin tokens. */
    @Volatile var lastTokenError: String? = null
        private set

    /** Motivo del último fallo al leer/validar la sesión cifrada (null = ok). */
    @Volatile var lastSessionError: String? = null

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
     * completa de redirect (…?code=…&state=…) o el code pelado.
     *
     * Garantía: NUNCA devuelve ok sin haber verificado el roundtrip
     * saveSession → loadSession (cifrado Keystore AES-GCM + SharedPreferences).
     */
    fun completePkceLogin(
        pending: PendingLogin,
        codeOrRedirectUrl: String,
        clientId: String = DEFAULT_CLIENT_ID
    ): AuthOutcome {
        val code = extractCode(codeOrRedirectUrl)
        if (code.isNullOrBlank()) {
            val reason = "No se encontró 'code=' en la URL pegada (esperaba una URL de redirección con ?code=…)"
            Log.w(TAG, "completePkceLogin: $reason")
            return AuthOutcome(null, reason)
        }
        lastTokenError = null
        val form = "client_id=" + urlEncode(clientId) +
            "&grant_type=authorization_code" +
            "&code=" + urlEncode(code) +
            "&redirect_uri=" + urlEncode(pending.redirectUri) +
            "&code_verifier=" + urlEncode(pending.codeVerifier) +
            "&client_unique_key=" + urlEncode(pending.clientUniqueKey)
        val json = postTokenForm(form)
            ?: return AuthOutcome(null, "Intercambio de token fallido: ${lastTokenError ?: "error desconocido"}")
        val session = sessionFromTokenResponse(json, clientId, pending.clientUniqueKey)
            ?: return AuthOutcome(null, "Respuesta de token sin access_token válido: ${safeJsonSummary(json)}")

        // Roundtrip inmediato: prohibido reportar éxito sin verificar persistencia.
        val saveError = saveSession(session)
        if (saveError != null) {
            val reason = "Login TIDAL OK pero el guardado cifrado falló (roundtrip save→load): $saveError"
            Log.w(TAG, reason)
            return AuthOutcome(null, reason)
        }
        lastSessionError = null
        Log.i(TAG, "sesión PKCE verificada (roundtrip ok) y guardada")
        return AuthOutcome(session, null)
    }

    /** Refresh automático (grant_type=refresh_token). null si falla. */
    fun refresh(session: Session): Session? {
        lastTokenError = null
        val rt = session.refreshToken
        if (rt.isNullOrBlank()) {
            lastTokenError = "la sesión no tiene refresh_token"
            return null
        }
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
     * refresh falla. El motivo queda en [lastSessionError]/[lastTokenError].
     */
    fun validSession(): Session? {
        val outcome = loadSessionWithReason()
        if (outcome.error != null) return null // lastSessionError ya seteado
        val s = outcome.session ?: return null
        if (!s.isExpired()) {
            lastSessionError = null
            return s
        }
        Log.i(TAG, "token expirado; intentando refresh…")
        val refreshed = refresh(s)
        if (refreshed == null) {
            lastSessionError = "token expirado y refresh falló: ${lastTokenError ?: "sin respuesta del servidor"}"
            return null
        }
        val saveError = saveSession(refreshed)
        if (saveError != null) {
            // El refresh funcionó aunque el guardado falle: usar en memoria.
            lastSessionError = "refresh OK pero no se pudo guardar la sesión nueva: $saveError"
            return refreshed
        }
        lastSessionError = null
        return refreshed
    }

    // --- Persistencia cifrada (con verificación) ---

    fun loadSession(): Session? = loadSessionWithReason().session

    /**
     * Lee la sesión cifrada informando el motivo exacto si algo falla:
     * - sin blob guardado → (null, null)  [sin sesión: estado normal]
     * - blob ilegible/cifrado incorrecto → (null, "Clase: mensaje")
     */
    fun loadSessionWithReason(): AuthOutcome {
        val hasBlob = try {
            SecureSessionStore.hasBlob()
        } catch (t: Throwable) {
            val reason = "SharedPreferences inaccesibles: ${t.javaClass.simpleName}: ${t.message}"
            lastSessionError = reason
            return AuthOutcome(null, reason)
        }
        if (!hasBlob) {
            lastSessionError = null
            return AuthOutcome(null, null)
        }
        return try {
            val plain = SecureSessionStore.decryptChecked()
            val session = parseSessionJson(plain)
            if (session == null) {
                val reason = "JSON de sesión corrupto tras descifrar"
                lastSessionError = reason
                return AuthOutcome(null, reason)
            }
            if (!session.isValid()) {
                val reason = "sesión descifrada sin access_token"
                lastSessionError = reason
                return AuthOutcome(null, reason)
            }
            lastSessionError = null
            AuthOutcome(session, null)
        } catch (t: Throwable) {
            val reason = "${t.javaClass.simpleName}: ${t.message}"
            lastSessionError = reason
            Log.w(TAG, "loadSessionWithReason falló: $reason")
            AuthOutcome(null, reason)
        }
    }

    /**
     * Guarda la sesión cifrada y VERIFICA el roundtrip (descifrar y releer).
     * @return null si todo OK; si no, el motivo exacto (clase+mensaje, sin tokens).
     */
    fun saveSession(session: Session): String? {
        return try {
            val plain = sessionToJson(session).toString()
            SecureSessionStore.encryptChecked(plain) // lanza con motivo exacto

            // Roundtrip inmediato: leer de nuevo y comparar.
            val backPlain = SecureSessionStore.decryptChecked()
            val back = parseSessionJson(backPlain)
                ?: return "roundtrip: JSON ilegible tras guardar"
            if (back.accessToken != session.accessToken) {
                return "roundtrip: access_token no coincide tras guardar"
            }
            if (back.expiresAtSec != session.expiresAtSec) {
                return "roundtrip: expires_at difiere tras guardar " +
                    "(esperado ${session.expiresAtSec}, leído ${back.expiresAtSec})"
            }
            null
        } catch (t: Throwable) {
            "${t.javaClass.simpleName}: ${t.message}"
        }
    }

    fun clearSession() {
        SecureSessionStore.clear()
        lastSessionError = null
        Log.i(TAG, "sesión eliminada")
    }

    fun hasSession(): Boolean = loadSession() != null

    // --- Import/export compatible con tiddl ---

    /**
     * Importa una sesión en formato tiddl:
     * v2 auth.json: {token, refresh_token, expires_at, user_id, country_code}
     * v3 tiddl.json: {"auth": {token, refresh_token, expires|expires_at, …}}
     */
    fun importAuthJson(content: String, clientId: String = DEFAULT_CLIENT_ID): AuthOutcome {
        val root = try {
            JSONObject(content)
        } catch (t: Throwable) {
            return AuthOutcome(null, "auth.json no es JSON válido: ${t.javaClass.simpleName}: ${t.message}")
        }
        val o = if (root.has("auth") && root.optJSONObject("auth") != null) {
            root.getJSONObject("auth")
        } else {
            root
        }
        val token = o.optString("token").ifBlank { o.optString("access_token") }
        if (token.isBlank()) {
            return AuthOutcome(null, "auth.json sin campo 'token' (ni 'access_token')")
        }
        val refreshToken = o.optString("refresh_token").ifBlank { o.optString("refreshToken") }
            .ifBlank { null }
        var expiresAt = o.optLong("expires_at").takeIf { it > 0L }
            ?: o.optLong("expires").takeIf { it > 0L }
            ?: 0L
        // Heurística segura segundos vs milisegundos: epoch en segundos ~1.7e9
        // (estable hasta el año 5138); en ms ~1.7e12. Solo dividimos si el
        // valor es claramente milisegundos (> 1e11). NUNCA al revés.
        if (expiresAt > 100_000_000_000L) expiresAt /= 1000L
        if (expiresAt <= 0L) {
            // Sin expiración conocida: asumo el expires_in típico (24 h).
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
        // Roundtrip inmediato (misma garantía que el login PKCE).
        val saveError = saveSession(session)
        if (saveError != null) {
            return AuthOutcome(null, "auth.json válido pero el guardado cifrado falló (roundtrip): $saveError")
        }
        lastSessionError = null
        Log.i(TAG, "importAuthJson OK verificado (user=${session.userId}, cc=${session.countryCode})")
        return AuthOutcome(session, null)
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

    // --- HTTP / helpers ---

    private fun sessionToJson(session: Session): JSONObject {
        val o = JSONObject()
        o.put("access_token", session.accessToken)
        session.refreshToken?.let { o.put("refresh_token", it) }
        o.put("expires_at", session.expiresAtSec)
        o.put("user_id", session.userId)
        o.put("country_code", session.countryCode)
        o.put("client_id", session.clientId)
        o.put("client_unique_key", session.clientUniqueKey)
        return o
    }

    private fun parseSessionJson(json: String): Session? {
        return try {
            val o = JSONObject(json)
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
            null // el llamador lo convierte en motivo explícito
        }
    }

    private fun sessionFromTokenResponse(json: JSONObject, clientId: String, cuk: String): Session? {
        val token = json.optString("access_token")
        if (token.isBlank()) {
            // NUNCA imprimir el JSON íntegro (contendría el token).
            Log.w(TAG, "token exchange sin access_token: ${safeJsonSummary(json)}")
            return null
        }
        val refreshToken = json.optString("refresh_token").ifBlank { null }
        val expiresIn = json.optLong("expires_in", 86400L).coerceAtLeast(60L)
        // expiresAt SIEMPRE en segundos epoch (now_seg + expires_in).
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
                // El body de error del servidor no contiene nuestros tokens.
                lastTokenError = "HTTP $code: ${body.take(200)}"
                Log.w(TAG, "token HTTP $code")
                return null
            }
            JSONObject(body)
        } catch (t: Throwable) {
            lastTokenError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "postTokenForm falló", t)
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** Resumen seguro de un JSON de respuesta: oculta cualquier campo token/secret. */
    private fun safeJsonSummary(json: JSONObject): String {
        return try {
            val sb = StringBuilder()
            val keys = json.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val shown = if (k.contains("token", true) || k.contains("secret", true)) {
                    "<oculto>"
                } else {
                    json.opt(k)?.toString()?.take(40) ?: "null"
                }
                sb.append(k).append('=').append(shown).append(' ')
            }
            sb.toString().take(220)
        } catch (_: Throwable) {
            "<resumen no disponible>"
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
 * Almacenamiento cifrado: AES-GCM 256 con clave de Android Keystore (no
 * extraíble) sobre SharedPreferences privadas. Blob = Base64(IV 12B || ciphertext).
 *
 * Diferencia con la versión anterior: NINGÚN catch silencioso. Los fallos se
 * propagan con clase+mensaje exactos, el commit() es síncrono y su resultado
 * se comprueba, y ante una clave vieja/corrupta del alias se rota la clave y
 * se reintenta una vez (el blob viejo pasa a ilegible y se limpia, reportando
 * el motivo).
 */
private object SecureSessionStore {

    private const val TAG = "TidalAuth"
    private const val PREFS = "toff_tidal_prefs"
    private const val KEY_ALIAS = "toff_tidal_session_key"
    private const val BLOB_FIELD = "session_blob"
    private const val KEYSTORE = "AndroidKeyStore"

    @Volatile
    private var cachedContext: Context? = null

    internal fun init(context: Context) {
        cachedContext = context.applicationContext
    }

    private fun requireContext(): Context =
        cachedContext ?: throw IllegalStateException("SecureSessionStore.init() no llamado (contexto nulo)")

    private fun prefs() = requireContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun hasBlob(): Boolean = prefs().getString(BLOB_FIELD, null) != null

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun deleteKey() {
        try {
            val ks = keyStore()
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        } catch (t: Throwable) {
            Log.w(TAG, "deleteKey falló", t)
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val existing = keyStore().getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        return generateKey()
    }

    private fun generateKey(): SecretKey {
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

    /** Cifra y persiste. Lanza con motivo exacto si algo falla (tras rotar clave). */
    @Throws(Exception::class)
    internal fun encryptChecked(plaintext: String) {
        try {
            writeBlob(plaintext, getOrCreateKey())
        } catch (first: Throwable) {
            Log.w(TAG, "encrypt falló; rotando clave Keystore", first)
            deleteKey()
            try {
                writeBlob(plaintext, generateKey())
            } catch (second: Throwable) {
                throw IllegalStateException(
                    "Keystore AES-GCM write: ${second.javaClass.simpleName}: ${second.message} " +
                        "(previo: ${first.javaClass.simpleName}: ${first.message})",
                    second
                )
            }
        }
    }

    private fun writeBlob(plaintext: String, key: SecretKey) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // El Keystore exige randomizedEncryptionRequired=true (default): el IV
        // lo genera el propio Keystore y NO se permite pasárselo al caller en
        // ENCRYPT_MODE (si no: InvalidAlgorithmParameterException
        // "Caller-provided IV not permitted"). Por eso se init SIN parámetros
        // y el IV resultante se lee con cipher.iv y se guarda con el ciphertext.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
            ?: throw IllegalStateException("El Keystore no devolvió IV tras init(ENCRYPT_MODE)")
        if (iv.isEmpty()) throw IllegalStateException("IV vacío devuelto por el Keystore")
        // GCM usa IV de 12 bytes; el formato del blob asume ese prefijo fijo.
        if (iv.size != 12) {
            throw IllegalStateException("IV inesperado de ${iv.size} bytes (GCM usa 12)")
        }
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val blob = Base64.encodeToString(iv + ct, Base64.NO_WRAP)
        // commit() síncrono: el roundtrip de verificación depende de que el
        // blob exista YA en memoria/disco.
        val committed = prefs().edit().putString(BLOB_FIELD, blob).commit()
        if (!committed) throw IllegalStateException("SharedPreferences.commit() = false (error de disco)")
    }

    /** Descifra el blob. Lanza con motivo exacto; limpia estado irrecuperable. */
    @Throws(Exception::class)
    internal fun decryptChecked(): String {
        val b64 = prefs().getString(BLOB_FIELD, null)
            ?: throw NoSuchElementException("session_blob ausente en SharedPreferences '$PREFS'")
        val raw = try {
            Base64.decode(b64, Base64.NO_WRAP)
        } catch (t: Throwable) {
            throw IllegalStateException("blob Base64 inválido: ${t.javaClass.simpleName}: ${t.message}")
        }
        if (raw.size <= 12) throw IllegalStateException("blob demasiado corto: ${raw.size} bytes")
        val iv = raw.copyOfRange(0, 12)
        val ct = raw.copyOfRange(12, raw.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (t: Throwable) {
            // Tag GCM inválido / clave incompatible: el blob es irrecuperable
            // con esta clave. Limpiar para no dejar el estado roto siempre.
            if (t is AEADBadTagException || t is InvalidKeyException ||
                t is InvalidAlgorithmParameterException
            ) {
                Log.w(TAG, "blob irrecuperable; limpiando estado cifrado", t)
                try {
                    prefs().edit().remove(BLOB_FIELD).commit()
                } catch (_: Throwable) {
                }
                deleteKey()
            }
            throw IllegalStateException("AES-GCM decrypt: ${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    internal fun clear() {
        try {
            prefs().edit().remove(BLOB_FIELD).commit()
        } catch (_: Throwable) {
        }
    }
}
