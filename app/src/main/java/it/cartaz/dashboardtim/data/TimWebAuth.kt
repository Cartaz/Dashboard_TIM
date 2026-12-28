package it.cartaz.dashboardtim.data

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.TimDefaults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Android WebView + CookieManager helpers for MyTIM authentication and silent SSO token refresh.
 * Never reuses a leftover `authToken` cookie while preserving SSO cookies across logins.
 */
object TimWebAuth {

    const val TOKEN_COOKIE = "authToken"
    private val COOKIE_URLS = listOf(TimDefaults.MYTIM_ORIGIN, TimDefaults.API_BASE_URL)

    /** Removes "; wv" from WebView default User-Agent so TIM SSO treats it as standard Chrome. */
    fun sanitizeUserAgent(rawUa: String): String =
        rawUa.replace("; wv)", ")").replace("; wv;", ";")

    /**
     * Drops only the `authToken` cookie (both host-only and `.tim.it` scoped), leaving SSO
     * cookies untouched so a valid SSO session can mint a fresh token automatically.
     * Suspends until Chromium's cookie store acknowledges all deletions and flushes off Main Thread.
     */
    suspend fun clearAuthTokenCookies() {
        val cm = CookieManager.getInstance()
        val expiredBase = "$TOKEN_COOKIE=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=0; Path=/"
        val operations = buildList {
            for (url in COOKIE_URLS) {
                add(url to "$expiredBase; Secure")
                add(url to expiredBase)
                add(url to "$expiredBase; Domain=.tim.it; Secure")
                add(url to "$expiredBase; Domain=.tim.it")
            }
            add("https://tim.it" to "$expiredBase; Domain=.tim.it; Secure")
            add("https://tim.it" to "$expiredBase; Domain=.tim.it")
        }

        suspendCancellableCoroutine { cont ->
            val remaining = AtomicInteger(operations.size)
            for ((url, cookie) in operations) {
                cm.setCookie(url, cookie) {
                    if (remaining.decrementAndGet() == 0 && cont.isActive) {
                        cont.resume(Unit)
                    }
                }
            }
        }
        withContext(Dispatchers.IO) {
            cm.flush()
        }
    }

    /** Reads the current non-empty `authToken` cookie value across MyTIM origins, if present. */
    fun readAuthTokenCookie(): String? {
        val cm = CookieManager.getInstance()
        for (url in COOKIE_URLS) {
            val raw = cm.getCookie(url) ?: continue
            val token = extractCookieValue(raw, TOKEN_COOKIE)
            if (!token.isNullOrEmpty()) return token
        }
        return null
    }

    fun extractCookieValue(cookieHeader: String, name: String): String? {
        for (part in cookieHeader.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq).trim()
            if (k == name) {
                val v = part.substring(eq + 1).trim()
                if (v.isNotEmpty()) return v
            }
        }
        return null
    }

    private fun parseHttpsUri(url: String?): URI? {
        if (url.isNullOrBlank()) return null
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    fun isLoggedInTrafficUrl(url: String?, host: String = TimDefaults.MYTIM_HOST): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        if (!uri.host.equals(host, ignoreCase = true)) return false
        val path = uri.path.orEmpty().lowercase()
        return !path.contains("authorize/login") && !path.contains("login-token")
    }

    fun isLoginRedirectUrl(url: String?): Boolean {
        val uri = parseHttpsUri(url) ?: return false
        val h = uri.host.lowercase()
        if (h != "tim.it" && !h.endsWith(".tim.it")) return false
        return uri.path.orEmpty().lowercase().contains("authorize/login")
    }

    /** Blocks non-http(s) schemes (like `mytim://` or `intent://`) so login stays inside WebView. */
    fun shouldBlockNavigation(uri: Uri?): Boolean {
        val scheme = uri?.scheme?.lowercase() ?: return false
        return scheme != "http" && scheme != "https" && scheme != "about"
    }

    private sealed interface SilentOutcome {
        data class Callback(val callback: TimOAuth.Callback) : SilentOutcome
        data class NetworkError(val message: String) : SilentOutcome
        data object LoginFormShown : SilentOutcome
    }

    /**
     * Headless SSO renewal: an offscreen WebView opens the OAuth authorize endpoint with the
     * saved SSO cookies and our own PKCE challenge. When MyTIM redirects to `login-token.html`
     * the code is intercepted (the website never sees it) and exchanged for fresh tokens.
     *
     * Returns null when MyTIM shows its login form (SSO expired: interactive login required).
     * Throws [DashboardError.Api] on network problems so callers don't ask for a login for nothing.
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun trySilentRefresh(
        context: Context,
        timeoutSeconds: Long = TimDefaults.SILENT_REFRESH_TIMEOUT_SECONDS,
    ): TimOAuth.Tokens? {
        val pkce = TimOAuth.Pkce.create()
        var webView: WebView? = null
        var loginFormTimeoutRunnable: Runnable? = null
        val outcome = CompletableDeferred<SilentOutcome>()
        val pageFinished = AtomicBoolean(false)

        val result: SilentOutcome? = try {
            withContext(Dispatchers.Main) {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)

                val wv = WebView(context.applicationContext)
                webView = wv
                cm.setAcceptThirdPartyCookies(wv, true)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    blockNetworkImage = true
                    userAgentString = sanitizeUserAgent(userAgentString)
                }
                val cancelLoginGrace = {
                    loginFormTimeoutRunnable?.let { wv.removeCallbacks(it) }
                    loginFormTimeoutRunnable = null
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val next = request?.url?.toString()
                        TimOAuth.parseCallback(next)?.let {
                            cancelLoginGrace()
                            outcome.complete(SilentOutcome.Callback(it))
                            return true
                        }
                        return shouldBlockNavigation(request?.url)
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        pageFinished.set(false)
                        cancelLoginGrace()
                        TimOAuth.parseCallback(url)?.let {
                            view?.stopLoading()
                            outcome.complete(SilentOutcome.Callback(it))
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        if (request?.isForMainFrame == true && !TimOAuth.isRedirect(request.url?.toString())) {
                            cancelLoginGrace()
                            outcome.complete(
                                SilentOutcome.NetworkError(
                                    "Il sito ${TimDefaults.MYTIM_HOST} non risponde da questa connessione: riprova più tardi o cambia rete.",
                                ),
                            )
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        val status = errorResponse?.statusCode ?: return
                        if (request?.isForMainFrame == true &&
                            status >= 500 &&
                            !TimOAuth.isRedirect(request.url?.toString())
                        ) {
                            cancelLoginGrace()
                            outcome.complete(
                                SilentOutcome.NetworkError(
                                    "Risposta HTTP $status da ${TimDefaults.MYTIM_HOST}: riprova più tardi.",
                                ),
                            )
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        pageFinished.set(true)
                        cancelLoginGrace()
                        if (isLoginRedirectUrl(url)) {
                            // Give auto-submitting SSO forms a short grace period before giving up.
                            val r = Runnable { outcome.complete(SilentOutcome.LoginFormShown) }
                            loginFormTimeoutRunnable = r
                            wv.postDelayed(r, LOGIN_FORM_GRACE_MS)
                        }
                    }
                }
                wv.loadUrl(pkce.authorizeUrl())
            }

            withTimeoutOrNull(timeoutSeconds * 1000L) {
                outcome.await()
            }
        } finally {
            withContext(Dispatchers.Main.immediate + NonCancellable) {
                try {
                    loginFormTimeoutRunnable?.let { webView?.removeCallbacks(it) }
                    loginFormTimeoutRunnable = null
                    webView?.apply {
                        stopLoading()
                        webViewClient = WebViewClient()
                        clearHistory()
                        removeAllViews()
                        destroy()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                }
            }
            withContext(Dispatchers.IO + NonCancellable) {
                try {
                    CookieManager.getInstance().flush()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                }
            }
        }

        return when (result) {
            is SilentOutcome.Callback -> when (val cb = result.callback) {
                is TimOAuth.Callback.Code -> try {
                    TimOAuth.exchangeCode(cb.code, pkce)
                } catch (_: DashboardError.Auth) {
                    null
                }
                is TimOAuth.Callback.Error -> null
            }
            is SilentOutcome.NetworkError -> throw DashboardError.Api(result.message)
            SilentOutcome.LoginFormShown -> null
            null -> {
                // Still loading: the connection is too slow, not a login problem.
                if (!pageFinished.get()) {
                    throw DashboardError.Api("MyTIM risponde troppo lentamente: riprova più tardi.")
                }
                null
            }
        }
    }

    /** How long the login form may stay loaded before giving up (lets auto-submitting pages finish). */
    private const val LOGIN_FORM_GRACE_MS = 3_000L
}
