package com.vtuli8709.nookstead.mobile

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.vtuli8709.nookstead.mobile.browser.StreamDetector
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loads a channel's source page in a tiny off-screen WebView and waits for it
 * to request the same HLS/DASH manifest with a fresh signature. Pages such as
 * CricHD hand out URLs that expire after ~10 minutes; re-opening the page makes
 * its player fetch a new URL for the same manifest.
 *
 * Mirror hosts (mz01/mz02) can serve the same manifest at the same path, so
 * matching is by stream kind and path, not by host.
 *
 * Only the first matching, different URL is reported. The caller disposes this
 * composable (and with it the WebView) as soon as it resolves or times out.
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
internal fun HiddenStreamResolver(
    pageUrl: String,
    targetUrl: String,
    targetType: String,
    generation: Int,
    onResolved: (String) -> Unit,
    onFailed: (String) -> Unit,
    modifier: Modifier = Modifier,
    timeoutMs: Long = 20_000L
) {
    val context = LocalContext.current
    val hookJs = remember { assetText(context, "capture_hook.js") }
    val scanJs = remember { assetText(context, "capture_scan.js") }
    val currentOnResolved by rememberUpdatedState(onResolved)
    val currentOnFailed by rememberUpdatedState(onFailed)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val done = remember(pageUrl, targetUrl, generation) { AtomicBoolean(false) }
    val target = remember(targetUrl) { targetUrl.trim() }
    val pageHost = remember(pageUrl) { StreamDetector.hostOf(pageUrl) }

    LaunchedEffect(pageUrl, targetUrl, generation) {
        delay(timeoutMs)
        if (done.compareAndSet(false, true)) {
            mainHandler.post { currentOnFailed("No fresh stream link was found on the source page.") }
        }
    }

    key(pageUrl, targetUrl, generation) {
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                fun deliver(url: String?) {
                    val clean = url?.trim().orEmpty()
                    if (!clean.startsWith("http://") && !clean.startsWith("https://")) return
                    if (clean == target) return
                    // HLS/DASH manifests may move between mirror hosts, so a
                    // fresh URL for the same path/kind replaces the target.
                    if (!StreamDetector.sameRefreshTarget(clean, target, targetType)) return
                    if (!StreamDetector.looksLikeDirectMedia(clean)) return
                    if (done.compareAndSet(false, true)) {
                        mainHandler.post { currentOnResolved(clean) }
                    }
                }

                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(1, 1)
                    setBackgroundColor(Color.TRANSPARENT)
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        blockNetworkImage = true
                        loadsImagesAutomatically = false
                        cacheMode = WebSettings.LOAD_DEFAULT
                    }
                    try {
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    } catch (_: Throwable) {
                    }
                    addJavascriptInterface(object {
                        @JavascriptInterface
                        fun onStream(url: String?, contentType: String?, source: String?) {
                            deliver(url)
                        }

                        @JavascriptInterface
                        fun onPopup(url: String?) {
                            // Popups/ads are never followed while refreshing.
                        }
                    }, "Nookstead")

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            deliver(request?.url?.toString())
                            return null
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            try {
                                if (hookJs.isNotEmpty()) view?.evaluateJavascript(hookJs, null)
                            } catch (_: Throwable) {
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            try {
                                if (hookJs.isNotEmpty()) view?.evaluateJavascript(hookJs, null)
                                if (scanJs.isNotEmpty()) view?.evaluateJavascript(scanJs, null)
                            } catch (_: Throwable) {
                            }
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val req = request ?: return true
                            if (!req.isForMainFrame) return false
                            val destHost = StreamDetector.hostOf(req.url.toString())
                            // Keep the page on its own site; ad redirects go elsewhere.
                            return pageHost.isNotEmpty() && !destHost.equals(pageHost, ignoreCase = true)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                            val destHost = StreamDetector.hostOf(url.orEmpty())
                            return pageHost.isNotEmpty() && !destHost.equals(pageHost, ignoreCase = true)
                        }
                    }

                    webChromeClient = object : WebChromeClient() {
                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onPermissionRequest(request: PermissionRequest) {
                            request?.deny()
                        }

                        override fun onGeolocationPermissionsShowPrompt(
                            origin: String?,
                            callback: GeolocationPermissions.Callback?
                        ) {
                            callback?.invoke(origin, false, false)
                        }
                    }

                    setDownloadListener { _, _, _, _, _ -> }
                    loadUrl(pageUrl)
                }
            },
            onRelease = { web ->
                try {
                    web.stopLoading()
                    web.removeJavascriptInterface("Nookstead")
                    web.loadUrl("about:blank")
                    web.destroy()
                } catch (_: Throwable) {
                }
            }
        )
    }
}

private fun assetText(context: android.content.Context, name: String): String = try {
    context.assets.open(name).bufferedReader().use { it.readText() }
} catch (_: Throwable) {
    ""
}
