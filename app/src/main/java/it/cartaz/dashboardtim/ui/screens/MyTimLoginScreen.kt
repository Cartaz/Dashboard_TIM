package it.cartaz.dashboardtim.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import it.cartaz.dashboardtim.core.TimDefaults
import it.cartaz.dashboardtim.data.TimOAuth
import it.cartaz.dashboardtim.data.TimWebAuth
import it.cartaz.dashboardtim.ui.theme.TimPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Interactive MyTIM WebView login screen.
 *
 * Runs MyTIM's own OAuth2 PKCE flow but intercepts the `login-token.html?code=…` redirect, so the
 * app exchanges the code itself and keeps the refresh token (the website discards it). If SSO is
 * still valid MyTIM answers straight away and the screen closes by itself. "Ricordami" is ticked
 * on the login form so MyTIM keeps the SSO session as long as it allows.
 *
 * Fallback: if the code exchange fails, it loads the MyTIM traffic page and captures the
 * `authToken` cookie like before (no refresh token in that case).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MyTimLoginScreen(
    previousToken: String = "",
    onTokensCaptured: (TimOAuth.Tokens) -> Unit,
    onDismiss: () -> Unit,
) {
    var progress by remember { mutableIntStateOf(10) }
    var currentUrl by remember { mutableStateOf("") }
    var captured by remember { mutableStateOf(false) }
    var exchanging by remember { mutableStateOf(false) }
    var legacyMode by rememberSaveable { mutableStateOf(false) }
    var legacyReady by rememberSaveable { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    val pkce = remember { TimOAuth.Pkce.create() }
    val scope = rememberCoroutineScope()

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onDismiss()
        }
    }

    fun startLegacyFlow() {
        if (legacyMode || captured) return
        legacyMode = true
    }

    fun handleCallback(callback: TimOAuth.Callback) {
        if (captured || exchanging || legacyMode) return
        when (callback) {
            is TimOAuth.Callback.Code -> {
                exchanging = true
                scope.launch {
                    val tokens = try {
                        TimOAuth.exchangeCode(callback.code, pkce)
                    } catch (e: CancellationException) {
                        throw e // screen closed: don't start the fallback flow
                    } catch (_: Exception) {
                        null
                    }
                    exchanging = false
                    if (tokens != null) {
                        withContext(Dispatchers.IO) { CookieManager.getInstance().flush() }
                        captured = true
                        onTokensCaptured(tokens)
                    } else {
                        startLegacyFlow()
                    }
                }
            }
            is TimOAuth.Callback.Error -> startLegacyFlow()
        }
    }

    // Legacy fallback: clear stale authToken cookies once, load traffic page, then poll cookie.
    LaunchedEffect(legacyMode) {
        if (!legacyMode) return@LaunchedEffect
        if (!legacyReady) {
            TimWebAuth.clearAuthTokenCookies()
            legacyReady = true
            webViewRef?.loadUrl(TimDefaults.MYTIM_TRAFFIC_URL)
        }
        while (!captured) {
            delay(450L)
            val url = webViewRef?.url ?: currentUrl
            if (TimWebAuth.isLoggedInTrafficUrl(url)) {
                val firstToken = TimWebAuth.readAuthTokenCookie()
                if (!firstToken.isNullOrEmpty() && firstToken != previousToken) {
                    // MyTIM may replace the token right after login completes (desktop parity).
                    delay(800L)
                    val finalToken = TimWebAuth.readAuthTokenCookie()
                        ?.takeIf { it.isNotEmpty() && it != previousToken }
                        ?: firstToken
                    withContext(Dispatchers.IO) { CookieManager.getInstance().flush() }
                    captured = true
                    onTokensCaptured(TimOAuth.Tokens.cookieOnly(finalToken))
                    break
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(TimPalette.Surface)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Accesso MyTIM",
                    color = TimPalette.TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Accedi in sicurezza su mytim.tim.it · Nessuna password salvata",
                    color = TimPalette.TextSecondary,
                    fontSize = 11.5.sp,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Chiudi",
                    tint = TimPalette.TextPrimary,
                )
            }
        }

        if (exchanging) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.5.dp),
                color = TimPalette.Accent,
                trackColor = TimPalette.SurfaceInset,
            )
        } else if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.5.dp),
                color = TimPalette.Accent,
                trackColor = TimPalette.SurfaceInset,
            )
        }

        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            factory = { ctx ->
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)

                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    cm.setAcceptThirdPartyCookies(this, true)
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        setSupportZoom(true)
                        builtInZoomControls = true
                        displayZoomControls = false
                        userAgentString = TimWebAuth.sanitizeUserAgent(userAgentString)
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            progress = newProgress
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): Boolean {
                            val next = request?.url?.toString()
                            if (!legacyMode) {
                                TimOAuth.parseCallback(next)?.let {
                                    handleCallback(it)
                                    return true
                                }
                            }
                            if (TimWebAuth.shouldBlockNavigation(request?.url)) return true
                            currentUrl = next.orEmpty()
                            return false
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            if (!legacyMode) {
                                TimOAuth.parseCallback(url)?.let {
                                    view?.stopLoading()
                                    handleCallback(it)
                                }
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            currentUrl = url.orEmpty()
                            if (TimWebAuth.isLoginRedirectUrl(url)) {
                                view?.evaluateJavascript(TICK_REMEMBER_ME_JS, null)
                            }
                        }
                    }
                    webViewRef = this
                    if (!legacyMode) {
                        loadUrl(pkce.authorizeUrl())
                    } else if (legacyReady) {
                        loadUrl(TimDefaults.MYTIM_TRAFFIC_URL)
                    }
                }
            },
            onRelease = { wv ->
                if (webViewRef === wv) webViewRef = null
                try {
                    wv.stopLoading()
                    wv.webViewClient = WebViewClient()
                    wv.webChromeClient = null
                    wv.clearHistory()
                    wv.clearCache(false)
                    wv.removeAllViews()
                    wv.destroy()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                }
            },
        )
    }
}

/** Ticks MyTIM's "Ricordami" checkbox so the SSO session survives as long as MyTIM allows. */
private const val TICK_REMEMBER_ME_JS =
    "(function(){var c=document.getElementById('remember');" +
        "if(c&&!c.checked){c.checked=true;c.dispatchEvent(new Event('change',{bubbles:true}));}})();"
