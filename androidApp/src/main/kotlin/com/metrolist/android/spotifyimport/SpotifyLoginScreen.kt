@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.android.spotifyimport

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.metrolist.android.playlistimport.ProviderLoginWindow
import com.metrolist.android.ui.isTrustedLoginUrl
import com.metrolist.android.ui.openExternalLoginUrl
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.back
import com.metrolist.shared.generated.resources.retry
import com.metrolist.shared.generated.resources.spotify_login_page_failed
import com.metrolist.shared.generated.resources.spotify_sign_in
import com.metrolist.shared.generated.resources.spotify_sign_in_again
import com.metrolist.shared.playlistimport.awaitProviderCredentials
import com.metrolist.shared.spotifyimport.spotifySessionCookie
import com.metrolist.shared.ui.components.ContainedLoadingIndicator
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.utils.BlockScreenshots
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import timber.log.Timber

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpotifyLoginScreen(
    isAuthenticating: Boolean,
    authenticationError: String?,
    onClearAuthenticationError: () -> Unit,
    onSessionCookie: (String) -> Unit,
    onNavigateBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    BlockScreenshots()
    val currentOnSessionCookie by rememberUpdatedState(onSessionCookie)
    var webView by remember { mutableStateOf<WebView?>(null) }
    var isPageLoading by remember { mutableStateOf(true) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var submittedCookie by remember { mutableStateOf<String?>(null) }

    fun submitCookieIfAvailable() {
        val cookie = readSpotifySessionCookie() ?: return
        if (cookie == submittedCookie) return
        submittedCookie = cookie
        webView?.stopLoading()
        Timber.tag(TAG).i("Spotify WebView session cookie detected")
        currentOnSessionCookie(cookie)
        clearSpotifySessionCookies()
    }

    LaunchedEffect(webView, authenticationError) {
        if (webView == null || authenticationError != null) return@LaunchedEffect
        awaitProviderCredentials { readSpotifySessionCookie() }
        submitCookieIfAvailable()
    }

    DisposableEffect(Unit) {
        onDispose {
            webView?.apply {
                stopLoading()
                removeAllViews()
                destroy()
            }
            Timber.tag(TAG).d("Spotify login WebView destroyed")
        }
    }

    ProviderLoginWindow(onDismissRequest = onNavigateBack) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(Res.string.spotify_sign_in)) },
                    navigationIcon = {
                        IconButton(onClick = onNavigateBack, shapes = IconButtonDefaults.shapes()) {
                            Icon(MetrolistIcons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(Res.string.back))
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                )
            },
        ) { paddingValues ->
            Box(Modifier.fillMaxSize().padding(paddingValues)) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { webViewContext ->
                        WebView(webViewContext).apply webView@{
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            webView = this
                            CookieManager.getInstance().apply {
                                setAcceptCookie(true)
                                setAcceptThirdPartyCookies(this@webView, true)
                            }
                            val requestedWithMode = installRequestedWithOverride(this)
                            Timber.tag(TAG).i("Spotify login X-Requested-With mode=%s", requestedWithMode)
                            webViewClient =
                                object : WebViewClient() {
                                    override fun onPageStarted(
                                        view: WebView,
                                        url: String?,
                                        favicon: Bitmap?,
                                    ) {
                                        if (requestedWithMode == REQUESTED_WITH_ON_PAGE_STARTED &&
                                            isSpotifyHost(url?.toUri()?.host)
                                        ) {
                                            view.evaluateJavascript(REQUESTED_WITH_OVERRIDE_JS, null)
                                        }
                                        isPageLoading = true
                                        pageError = null
                                        url?.toUri()?.let { Timber.tag(TAG).d("Spotify WebView loading host=%s path=%s", it.host, it.path) }
                                        submitCookieIfAvailable()
                                    }

                                    override fun onPageFinished(
                                        view: WebView,
                                        url: String?,
                                    ) {
                                        isPageLoading = false
                                        CookieManager.getInstance().flush()
                                        url?.toUri()?.let { Timber.tag(TAG).d("Spotify WebView loaded host=%s path=%s", it.host, it.path) }
                                        submitCookieIfAvailable()
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        super.doUpdateVisitedHistory(view, url, isReload)
                                        submitCookieIfAvailable()
                                    }

                                    override fun onReceivedError(
                                        view: WebView,
                                        request: WebResourceRequest,
                                        error: WebResourceError,
                                    ) {
                                        if (!request.isForMainFrame) return
                                        Timber.tag(TAG).w(
                                            "Spotify WebView failed code=%d host=%s",
                                            error.errorCode,
                                            request.url.host,
                                        )
                                        isPageLoading = false
                                        scope.launch { pageError = getString(Res.string.spotify_login_page_failed, error.description) }
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView,
                                        request: WebResourceRequest,
                                    ): Boolean {
                                        if (!request.isForMainFrame) return false
                                        val targetUrl = request.url.toString()
                                        val scheme = request.url.scheme?.lowercase()
                                        if (scheme == "spotify" || scheme == "intent") {
                                            return true
                                        }
                                        if (isTrustedLoginUrl(targetUrl, SPOTIFY_ACCOUNTS_URL)) {
                                            return false
                                        }
                                        openExternalLoginUrl(view.context, targetUrl)
                                        return true
                                    }
                                }
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                javaScriptCanOpenWindowsAutomatically = true
                                setSupportMultipleWindows(false)
                                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                allowFileAccess = false
                                allowContentAccess = false
                                cacheMode = WebSettings.LOAD_DEFAULT
                                // Keep the real WebView UA so it matches Sec-CH-UA; Spotify rejects mismatched UAs on /login/code/send.
                                userAgentString = WebSettings.getDefaultUserAgent(webViewContext)
                            }
                            webChromeClient =
                                object : WebChromeClient() {
                                    override fun onPermissionRequest(request: PermissionRequest) {
                                        val host = request.origin?.host?.lowercase().orEmpty()
                                        val wantsProtectedMedia =
                                            request.resources.contains(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)
                                        if (wantsProtectedMedia && isSpotifyHost(host)) {
                                            request.grant(arrayOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID))
                                        } else {
                                            request.deny()
                                        }
                                    }
                                }
                            loadUrl(SPOTIFY_LOGIN_URL)
                        }
                    },
                )

                if ((isPageLoading || isAuthenticating) && pageError == null && authenticationError == null) {
                    ContainedLoadingIndicator(Modifier.align(Alignment.Center))
                }

                (authenticationError ?: pageError)?.let { error ->
                    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = error,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                            Button(
                                onClick = {
                                    val hadAuthError = authenticationError != null
                                    val currentUrl = webView?.url.orEmpty()
                                    submittedCookie = null
                                    pageError = null
                                    onClearAuthenticationError()
                                    if (hadAuthError || currentUrl.isBlank() || currentUrl.contains("/error")) {
                                        clearSpotifySessionCookies()
                                        webView?.loadUrl(SPOTIFY_LOGIN_URL)
                                    } else {
                                        webView?.reload()
                                    }
                                },
                                modifier = Modifier.padding(top = 16.dp),
                                shapes = ButtonDefaults.shapes(),
                            ) {
                                Text(stringResource(Res.string.retry))
                            }
                            if (authenticationError != null) {
                                Button(
                                    onClick = {
                                        submittedCookie = null
                                        pageError = null
                                        onClearAuthenticationError()
                                        clearSpotifySessionCookies()
                                        webView?.loadUrl(SPOTIFY_LOGIN_URL)
                                    },
                                    modifier = Modifier.padding(top = 8.dp),
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(Res.string.spotify_sign_in_again))
                                }
                            }
                        }
                    }
                }
            }
        }

        BackHandler {
            if (webView?.canGoBack() == true && authenticationError == null && pageError == null) {
                webView?.goBack()
            } else {
                onNavigateBack()
            }
        }
    }
}

private fun isSpotifyHost(host: String?): Boolean {
    val normalized = host?.lowercase() ?: return false
    return normalized == "spotify.com" || normalized.endsWith(".spotify.com")
}

private fun readSpotifySessionCookie(flush: Boolean = false): String? {
    val cookieManager = CookieManager.getInstance()
    if (flush) cookieManager.flush()
    for (url in SPOTIFY_COOKIE_URLS) {
        spotifySessionCookie(cookieManager.getCookie(url))?.let { return it }
    }
    return null
}

private fun clearSpotifySessionCookies() {
    val cookieManager = CookieManager.getInstance()
    val targets =
        listOf(
            SPOTIFY_OPEN_URL to ".spotify.com",
            SPOTIFY_ACCOUNTS_URL to ".spotify.com",
            SPOTIFY_ACCOUNTS_URL to "accounts.spotify.com",
            SPOTIFY_OPEN_URL to "open.spotify.com",
        )
    for ((url, domain) in targets) {
        for (name in SPOTIFY_AUTH_COOKIE_NAMES) {
            cookieManager.setCookie(url, "$name=; Max-Age=0; Path=/; Domain=$domain; Secure")
        }
    }
    cookieManager.flush()
    Timber.tag(TAG).i("Cleared stale Spotify WebView session cookies")
}

/**
 * Android WebView attaches the app package name in `X-Requested-With` on every request.
 * Since December 2026 Spotify's `/login/code/send` rejects third-party app package names with
 * HTTP 400 ("Oops! Something went wrong" right after the email step). Remove the header natively
 * when supported, or override it to `XMLHttpRequest` on same-origin Spotify requests otherwise.
 */
private fun installRequestedWithOverride(webView: WebView): String =
    when {
        WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST) -> {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(webView.settings, emptySet())
            "removed"
        }

        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) -> {
            WebViewCompat.addDocumentStartJavaScript(webView, REQUESTED_WITH_OVERRIDE_JS, setOf("https://*.spotify.com"))
            "documentStart"
        }

        else -> {
            REQUESTED_WITH_ON_PAGE_STARTED
        }
    }

private const val REQUESTED_WITH_ON_PAGE_STARTED = "pageStarted"

private const val REQUESTED_WITH_OVERRIDE_JS = """
(() => {
  if (window.__btmixRequestedWith) return;
  window.__btmixRequestedWith = true;
  const value = 'XMLHttpRequest';
  const sameOrigin = (url) => {
    try { return new URL(url, location.href).origin === location.origin; } catch (e) { return false; }
  };
  const originalFetch = window.fetch;
  window.fetch = function (input, init) {
    const request = new Request(input, init);
    if (!sameOrigin(request.url) || request.headers.has('X-Requested-With')) return originalFetch.call(this, request);
    const headers = new Headers(request.headers);
    headers.set('X-Requested-With', value);
    return originalFetch.call(this, new Request(request, { headers }));
  };
  const open = XMLHttpRequest.prototype.open;
  const send = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (method, url) {
    this.__btmixSameOrigin = sameOrigin(url);
    return open.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function () {
    if (this.__btmixSameOrigin) {
      try { this.setRequestHeader('X-Requested-With', value); } catch (e) {}
    }
    return send.apply(this, arguments);
  };
})();
"""

private const val TAG = "SpotifyImport"
private const val SPOTIFY_ACCOUNTS_URL = "https://accounts.spotify.com/"
private const val SPOTIFY_STATUS_URL = "https://accounts.spotify.com/status"
private const val SPOTIFY_OPEN_URL = "https://open.spotify.com/"
private val SPOTIFY_COOKIE_URLS = listOf(SPOTIFY_ACCOUNTS_URL, SPOTIFY_STATUS_URL, SPOTIFY_OPEN_URL)
private val SPOTIFY_AUTH_COOKIE_NAMES = listOf("sp_dc", "sp_t", "sp_key", "sp_landing", "sp_landingref")
private const val SPOTIFY_LOGIN_URL =
    "https://accounts.spotify.com/login?continue=https%3A%2F%2Faccounts.spotify.com%2Fstatus"
