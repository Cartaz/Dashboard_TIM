package it.cartaz.dashboardtim.data

import android.net.Uri
import android.util.Log
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.SavedSession
import it.cartaz.dashboardtim.core.TimDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.FormBody
import okhttp3.Request
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import android.util.Base64 as AndroidBase64

/**
 * OAuth2 Authorization Code + PKCE flow used by mytim.tim.it (`login-authorize.html` →
 * `api.tim.it/auth/oauth/v2/authorize` → `login-token.html?code=…` → `/token`).
 *
 * The website throws the refresh token away and only keeps `authToken` as a cookie; doing the
 * code exchange ourselves keeps the refresh token so the session can be renewed with a single
 * HTTP call, without opening MyTIM again.
 */
object TimOAuth {

    private const val TAG = "TimOAuth"

    const val CLIENT_ID = "017da076-4447-4b82-89df-10cf1c15471a"
    const val REDIRECT_URI = "https://mytim.tim.it/login-token.html"
    const val AUTHORIZE_URL = "${TimDefaults.API_BASE_URL}/auth/oauth/v2/authorize"
    const val TOKEN_URL = "${TimDefaults.API_BASE_URL}/auth/oauth/v2/token"
    private const val SCOPE = "openid oob"

    /** Same prompt the website sends: reuse the SSO session, show the login form only if needed. */
    const val PROMPT_SSO = "none SSO"

    private val RANDOM = SecureRandom()
    private val VERIFIER_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray()
    private val ISO_DT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

    class Pkce private constructor(val verifier: String, val state: String, val nonce: String) {
        val challenge: String = base64Url(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
        )

        fun authorizeUrl(prompt: String = PROMPT_SSO): String =
            Uri.parse(AUTHORIZE_URL).buildUpon()
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("client_id", CLIENT_ID)
                .appendQueryParameter("redirect_uri", REDIRECT_URI)
                .appendQueryParameter("scope", SCOPE)
                .appendQueryParameter("prompt", prompt)
                .appendQueryParameter("nonce", nonce)
                .appendQueryParameter("state", state)
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .build()
                .toString()

        companion object {
            fun create(): Pkce = Pkce(
                verifier = randomString(VERIFIER_CHARS, 128),
                state = TimDefaults.MYTIM_ORIGIN + "/",
                nonce = randomString(VERIFIER_CHARS, 12),
            )
        }
    }

    data class Tokens(
        val accessToken: String,
        val refreshToken: String,
        val expiresInSec: Long,
        val refreshExpiresInSec: Long,
        /** Captured from the website's `authToken` cookie: there is no refresh token. */
        val fromCookie: Boolean = false,
    ) {
        /** Builds the session to persist, keeping the old refresh token if the server did not rotate it. */
        fun toSession(previous: SavedSession, nowEpochSec: Long = nowEpochSec()): SavedSession =
            previous.copy(
                authToken = accessToken,
                // A cookie-only login must not keep a stale refresh token; a refresh that does not
                // rotate the refresh token keeps the previous one.
                refreshToken = if (fromCookie) "" else refreshToken.ifEmpty { previous.refreshToken },
                accessExpiresAt = if (expiresInSec > 0) nowEpochSec + expiresInSec else 0L,
                refreshExpiresAt = when {
                    fromCookie -> 0L
                    refreshExpiresInSec > 0 -> nowEpochSec + refreshExpiresInSec
                    refreshToken.isNotEmpty() -> 0L
                    else -> previous.refreshExpiresAt
                },
                updatedAt = LocalDateTime.now().format(ISO_DT_FMT),
            )

        companion object {
            /** Token captured from the website's `authToken` cookie (legacy fallback, no refresh token). */
            fun cookieOnly(accessToken: String) = Tokens(accessToken.trim(), "", 0L, 0L, fromCookie = true)
        }
    }

    /** Outcome of a navigation reaching [REDIRECT_URI]. */
    sealed class Callback {
        data class Code(val code: String) : Callback()
        data class Error(val error: String) : Callback()
    }

    fun isRedirect(url: String?): Boolean = url != null && url.startsWith(REDIRECT_URI)

    /** Parses `login-token.html?code=…` (or `?error=…`); null when [url] is not the redirect URI. */
    fun parseCallback(url: String?): Callback? {
        if (!isRedirect(url)) return null
        val uri = Uri.parse(url)
        val code = uri.getQueryParameter("code")
        if (!code.isNullOrBlank()) return Callback.Code(code)
        return Callback.Error(uri.getQueryParameter("error") ?: "missing_code")
    }

    suspend fun exchangeCode(code: String, pkce: Pkce): Tokens = postToken(
        FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", REDIRECT_URI)
            .add("client_id", CLIENT_ID)
            .add("code_verifier", pkce.verifier)
            .build(),
        what = "authorization_code",
    )

    /**
     * Renews the access token with the stored refresh token.
     * Throws [DashboardError.Auth] when the refresh token is no longer valid (new login needed)
     * and [DashboardError.Api] on network errors (keep the refresh token and retry later).
     */
    suspend fun refresh(refreshToken: String): Tokens = postToken(
        FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", CLIENT_ID)
            .build(),
        what = "refresh_token",
    )

    private suspend fun postToken(body: FormBody, what: String): Tokens {
        val request = Request.Builder()
            .url(TOKEN_URL)
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
            .header("Origin", TimDefaults.MYTIM_ORIGIN)
            .header("Referer", "${TimDefaults.MYTIM_ORIGIN}/")
            .header("User-Agent", TimDefaults.USER_AGENT)
            .post(body)
            .build()

        val call = TimApiClient.SHARED_HTTP_CLIENT.newCall(request)
        val (code, text) = try {
            runInterruptible(Dispatchers.IO) {
                call.execute().use { resp -> resp.code to (resp.body?.string().orEmpty()) }
            }
        } catch (e: IOException) {
            throw DashboardError.Api("Errore di rete verso TIM: ${e.message ?: e.javaClass.simpleName}")
        }

        // Only 400/401 mean "this grant is dead" (KC020 refresh token not found, KC004 code not valid).
        // Anything else (429, 408, 5xx…) is transient: the caller must keep the refresh token.
        if (code == 400 || code == 401) {
            Log.i(TAG, "$what rejected: HTTP $code ${errorCodeOf(text)}")
            throw DashboardError.Auth("Sessione MyTIM scaduta: serve un nuovo accesso.")
        }
        if (code !in 200..299) {
            throw DashboardError.Api("Risposta HTTP $code dal servizio di accesso TIM.")
        }

        val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            ?: throw DashboardError.Api("Risposta non valida dal servizio di accesso TIM.")

        fun str(key: String): String =
            (obj[key] as? JsonPrimitive)?.content?.trim().orEmpty()

        val access = str("access_token")
        if (access.isEmpty()) throw DashboardError.Auth("Il servizio di accesso TIM non ha restituito un token.")

        val tokens = Tokens(
            accessToken = access,
            refreshToken = str("refresh_token"),
            expiresInSec = str("expires_in").toLongOrNull() ?: 0L,
            refreshExpiresInSec = str("refresh_expires_in").toLongOrNull() ?: 0L,
        )
        // Lifetimes only (never token values): useful to understand how long a session lasts.
        Log.i(
            TAG,
            "$what ok: expires_in=${tokens.expiresInSec}s refresh_token=${tokens.refreshToken.isNotEmpty()} " +
                "refresh_expires_in=${tokens.refreshExpiresInSec}s keys=${obj.keys.sorted()}",
        )
        return tokens
    }

    private fun errorCodeOf(body: String): String =
        runCatching {
            val obj = Json.parseToJsonElement(body) as JsonObject
            listOfNotNull(
                (obj["errorCode"] as? JsonPrimitive)?.content,
                (obj["error"] as? JsonPrimitive)?.content,
            ).joinToString(" ")
        }.getOrDefault("")

    fun nowEpochSec(): Long = System.currentTimeMillis() / 1000L

    private fun randomString(alphabet: CharArray, length: Int): String {
        val out = CharArray(length)
        for (i in 0 until length) out[i] = alphabet[RANDOM.nextInt(alphabet.size)]
        return String(out)
    }

    private fun base64Url(bytes: ByteArray): String =
        AndroidBase64.encodeToString(bytes, AndroidBase64.URL_SAFE or AndroidBase64.NO_PADDING or AndroidBase64.NO_WRAP)
}
