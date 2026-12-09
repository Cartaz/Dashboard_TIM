package it.cartaz.dashboardtim.data

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.TimDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
     * Invokes [onComplete] once Chromium's cookie store acknowledges all deletions.
     */
    fun clearAuthTokenCookies(onComplete: (() -> Unit)? = null) {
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

        if (onComplete == null) {
            for ((url, cookie) in operations) {
                cm.setCookie(url, cookie)
            }
            cm.flush()
            return
        }

        val remaining = AtomicInteger(operations.size)
        for ((url, cookie) in operations) {
            cm.setCookie(url, cookie) {
                if (remaining.decrementAndGet() == 0) {
                    cm.flush()
                    onComplete()
                }
            }
        }
    }

    suspend fun clearAuthTokenCookiesSuspended() = suspendCancellableCoroutine<Unit> { cont ->
        clearAuthTokenCookies {
            if (cont.isActive) cont.resume(Unit)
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

    fun isLoggedInTrafficUrl(url: String?, host: String = TimDefaults.MYTIM_HOST): Boolean {
        if (url.isNullOrBlank()) return false
        return url.contains(host) &&
            !url.contains("authorize/login") &&
            !url.contains("login-token")
    }

    fun isLoginRedirectUrl(url: String?): Boolean =
        url != null && url.contains("authorize/login")

    /** Blocks non-http(s) schemes (like `mytim://` or `intent://`) so login stays inside WebView. */
    fun shouldBlockNavigation(uri: Uri?): Boolean {
        val scheme = uri?.scheme?.lowercase() ?: return false
        return scheme != "http" && scheme != "https" && scheme != "about"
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
        val deadlineMs = System.currentTimeMillis() + timeoutSeconds * 1000L
        val pkce = TimOAuth.Pkce.create()
        var webView: WebView? = null
        val callback = AtomicReference<TimOAuth.Callback?>(null)
        val loginFormSinceMs = AtomicLong(0L)
        val networkError = AtomicBoolean(false)
        val pageFinished = AtomicBoolean(false)

        try {
            withContext(Dispatchers.Main) {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)

                val wv = WebView(context.applicationContext)
                webView = wv
                cm.setAcceptThirdPartyCookies(wv, true)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    userAgentString = sanitizeUserAgent(userAgentString)
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean {
                        val next = request?.url?.toString()
                        TimOAuth.parseCallback(next)?.let {
                            callback.compareAndSet(null, it)
                            return true
                        }
                        return shouldBlockNavigation(request?.url)
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        pageFinished.set(false)
                        TimOAuth.parseCallback(url)?.let {
                            view?.stopLoading()
                            callback.compareAndSet(null, it)
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        if (request?.isForMainFrame == true && !TimOAuth.isRedirect(request.url?.toString())) {
                            networkError.set(true)
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        pageFinished.set(true)
                        if (isLoginRedirectUrl(url)) {
                            loginFormSinceMs.compareAndSet(0L, System.currentTimeMillis())
                        } else {
                            loginFormSinceMs.set(0L)
                        }
                    }
                }
                wv.loadUrl(pkce.authorizeUrl())
            }

            while (callback.get() == null) {
                if (networkError.get()) {
                    throw DashboardError.Api(
                        "Il sito ${TimDefaults.MYTIM_HOST} non risponde da questa connessione: riprova più tardi o cambia rete.",
                    )
                }
                val now = System.currentTimeMillis()
                if (now >= deadlineMs) {
                    // Still loading: the connection is too slow, not a login problem.
                    if (!pageFinished.get()) {
                        throw DashboardError.Api("MyTIM risponde troppo lentamente: riprova più tardi.")
                    }
                    return null
                }
                val since = loginFormSinceMs.get()
                // The login form stayed on screen: SSO is gone and nobody can type the password.
                if (since != 0L && now - since >= LOGIN_FORM_GRACE_MS) return null
                delay(150L)
            }
        } finally {
            withContext(Dispatchers.Main.immediate + NonCancellable) {
                runCatching {
                    webView?.apply {
                        stopLoading()
                        clearHistory()
                        removeAllViews()
                        destroy()
                    }
                }
            }
        }

        return when (val cb = callback.get()) {
            is TimOAuth.Callback.Code -> try {
                TimOAuth.exchangeCode(cb.code, pkce)
            } catch (_: DashboardError.Auth) {
                null
            }
            else -> null
        }
    }

    /** How long the login form may stay loaded before giving up (lets auto-submitting pages finish). */
    private const val LOGIN_FORM_GRACE_MS = 3_000L
}
