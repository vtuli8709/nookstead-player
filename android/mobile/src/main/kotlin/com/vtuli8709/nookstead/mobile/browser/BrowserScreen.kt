package com.vtuli8709.nookstead.mobile.browser

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.mobile.NooksteadAppState
import com.vtuli8709.nookstead.mobile.displayTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.util.Locale

/** One shared ad-block manager for the whole process. */
object BrowserAds {
    @Volatile
    private var manager: AdBlockManager? = null

    fun get(context: Context): AdBlockManager =
        manager ?: synchronized(this) {
            manager ?: AdBlockManager(context.applicationContext).also { manager = it }
        }
}

/** Per-page capture state shared between WebView callbacks and Compose. */
private class BrowserHolder {
    @Volatile var pageUrl: String = ""
    @Volatile var pageTitle: String = ""
    val session = CaptureSession()
}

/**
 * One browser tab: its own WebView, capture session and observable UI state.
 * Private tabs never write history, the last-page pref or the saved-tab list.
 */
private class BrowserTab(
    val id: Long,
    val private: Boolean,
    val holder: BrowserHolder,
    val webView: WebView
) {
    var currentUrl by mutableStateOf("")
    var title by mutableStateOf("")
    var atHome by mutableStateOf(true)
    var candidates by mutableStateOf<List<CaptureSession.Candidate>>(emptyList())
    var panelDismissed by mutableStateOf(false)
    var blocked by mutableStateOf(0)
    var loading by mutableStateOf(false)
    var progress by mutableStateOf(0)
    var canGoBack by mutableStateOf(false)
    var canGoForward by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

private const val MAX_TABS = 8

private const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

private fun readAsset(context: Context, name: String): String = try {
    context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
} catch (_: Throwable) {
    ""
}

/**
 * Turns what the user typed into a URL to open: full http(s) URLs and
 * host-like input are normalized, anything else becomes a web search.
 */
internal fun browserTarget(raw: String, engine: SearchEngine = SearchEngine.DUCKDUCKGO): String? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    val lower = t.lowercase(Locale.ROOT)
    if (lower.startsWith("http://") || lower.startsWith("https://")) return t
    val looksLikeHost = t.contains(".") || t.contains(":") || lower.startsWith("localhost")
    if (looksLikeHost) {
        val normalized = StreamDetector.normalizeAddressInput(t)
        if (normalized != null) return normalized
        if (t.contains("://") || !t.contains(' ')) return null
    }
    return engine.queryUrl + Uri.encode(t)
}

private fun blockedResponse(): WebResourceResponse = WebResourceResponse(
    "text/plain",
    "utf-8",
    200,
    "OK",
    mapOf("Cache-Control" to "no-store"),
    ByteArrayInputStream(ByteArray(0))
)

/**
 * In-app capture browser: ad-blocked WebView, stream detection panel and
 * one-tap "Play" that saves the stream to the same library the player and
 * desktop sync use. Includes tabs, private tabs, navigation controls,
 * bookmarks, quick links, history, long-press link actions, find in page,
 * desktop-site mode, downloads, sharing and browsing-data controls.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    state: NooksteadAppState,
    initialUrl: String? = null,
    onBack: () -> Unit,
    onPlay: (String) -> Unit,
    onUrlChange: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val ads = remember { BrowserAds.get(context) }
    val main = remember { Handler(Looper.getMainLooper()) }
    val hookJs = remember { readAsset(context, "capture_hook.js") }
    val scanJs = remember { readAsset(context, "capture_scan.js") }

    val playChannel = rememberUpdatedState(onPlay)
    val urlChanged = rememberUpdatedState(onUrlChange)

    var address by remember { mutableStateOf(TextFieldValue(initialUrl.orEmpty())) }
    var addressFocused by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var adStatus by remember { mutableStateOf(ads.status) }
    var menuOpen by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var desktopMode by remember { mutableStateOf(BrowserStore.desktopMode(context)) }
    var bookmarks by remember { mutableStateOf(BrowserStore.bookmarks(context)) }
    var recent by remember { mutableStateOf(BrowserStore.history(context)) }
    var quickLinks by remember { mutableStateOf(BrowserStore.quickLinks(context)) }
    var searchEngine by remember { mutableStateOf(BrowserStore.searchEngine(context)) }
    var searchDialogOpen by remember { mutableStateOf(false) }
    var findOpen by remember { mutableStateOf(false) }
    var findQuery by remember { mutableStateOf("") }
    var findTotal by remember { mutableStateOf(0) }
    var findActive by remember { mutableStateOf(0) }
    var linkDialog by remember { mutableStateOf<String?>(null) }
    var tabOverviewOpen by remember { mutableStateOf(false) }
    val findFocus = remember { FocusRequester() }

    // Tabs live in a snapshot list; the active tab's state drives the toolbar.
    val tabs = remember { mutableStateListOf<BrowserTab>() }
    var activeTabId by remember { mutableStateOf(0L) }
    var activeNormalIndex by remember { mutableStateOf(0) }
    val nextTabId = remember { longArrayOf(1L) }

    fun candidateTitle(c: CaptureSession.Candidate): String {
        val pageTitle = c.pageTitle?.trim().orEmpty()
        if (pageTitle.isNotEmpty()) return pageTitle.take(160)
        return StreamDetector.defaultTitleFor(c.url, c.type)
    }

    fun refreshCandidates(tab: BrowserTab) {
        tab.candidates = tab.holder.session.ranked()
    }

    fun bumpBlocked(tab: BrowserTab) {
        main.post { tab.blocked = tab.blocked + 1 }
    }

    fun saveCandidate(c: CaptureSession.Candidate, thenPlay: Boolean) {
        scope.launch {
            try {
                val channel = state.upsertBrowserStream(
                    url = c.url,
                    title = candidateTitle(c),
                    type = c.type.orEmpty(),
                    pageUrl = c.pageUrl.orEmpty(),
                    source = "browser"
                )
                message = "Saved: " + displayTitle(channel)
                if (thenPlay) playChannel.value(channel.id)
            } catch (e: Throwable) {
                message = e.message ?: "Could not save the stream"
            }
        }
    }

    fun handleStreamFound(tab: BrowserTab, url: String, contentType: String, source: String) {
        val clean = url.trim()
        if (!StreamDetector.isHttp(clean)) return
        val ct = contentType.trim()
        val type = StreamDetector.classify(clean, ct)
        if (!StreamDetector.isPlayable(type)) return
        val blocker = ads.blocker
        if (blocker != null && blocker.shouldBlock(clean, tab.holder.pageUrl, AdBlocker.T_MEDIA)) return
        val result = tab.holder.session.add(clean, ct, source)
        if (result.candidate == null) return
        if (result.isNew || result.changed) refreshCandidates(tab)
    }

    fun handlePopupBlocked(tab: BrowserTab, url: String) {
        main.post { tab.blocked = tab.blocked + 1 }
        val clean = url.trim()
        if (!StreamDetector.isHttp(clean)) return
        val type = StreamDetector.classify(clean, "")
        if (!StreamDetector.isPlayable(type)) return
        val blocker = ads.blocker
        if (blocker == null || !blocker.shouldBlock(clean, tab.holder.pageUrl, AdBlocker.T_MEDIA)) {
            handleStreamFound(tab, clean, "", "popup")
        }
    }

    fun handleNavigationToStream(tab: BrowserTab, url: String, type: String) {
        val result = tab.holder.session.add(url, "", "navigation")
        val candidate = result.candidate
        if (candidate != null) {
            refreshCandidates(tab)
            saveCandidate(candidate, thenPlay = true)
        }
    }

    fun handleNavigation(tab: BrowserTab, url: String, hasGesture: Boolean, isRedirect: Boolean): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            val type = StreamDetector.classify(url, "")
            if (StreamDetector.isPlayable(type)) {
                handleNavigationToStream(tab, url, type)
                return true
            }
            // Never block the first page the user opens from a blank browser.
            if (tab.holder.pageUrl.isBlank()) return false
            val host = StreamDetector.hostOf(url)
            val pageHost = StreamDetector.hostOf(tab.holder.pageUrl)
            val blocker = ads.blocker
            if (host != pageHost && blocker != null && blocker.shouldBlock(url, tab.holder.pageUrl, AdBlocker.T_DOC)) {
                bumpBlocked(tab)
                return true
            }
            return false
        }
        if (lower.startsWith("about:") || lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("javascript:")) return false
        // intent://, market://, tg:// and other app schemes: ad redirects use these to escape the browser.
        bumpBlocked(tab)
        return true
    }

    fun injectHooks(tab: BrowserTab) {
        try {
            if (hookJs.isNotEmpty()) tab.webView.evaluateJavascript(hookJs, null)
            if (scanJs.isNotEmpty()) tab.webView.evaluateJavascript(scanJs, null)
        } catch (_: Throwable) {
        }
    }

    fun updateNav(tab: BrowserTab) {
        try {
            tab.canGoBack = tab.webView.canGoBack()
            tab.canGoForward = tab.webView.canGoForward()
        } catch (_: Throwable) {
        }
    }

    fun currentTab(): BrowserTab? = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()

    fun activeWebView(): WebView? = currentTab()?.webView

    fun closeFind() {
        findOpen = false
        findQuery = ""
        findTotal = 0
        findActive = 0
        try {
            activeWebView()?.clearMatches()
        } catch (_: Throwable) {
        }
        try {
            focusManager.clearFocus()
        } catch (_: Throwable) {
        }
    }

    fun stepFind(forward: Boolean) {
        if (findQuery.isEmpty() || findTotal <= 0) return
        val wv = activeWebView() ?: return
        try {
            wv.findNext(forward)
        } catch (_: Throwable) {
        }
        findActive = if (forward) {
            if (findActive >= findTotal) 1 else findActive + 1
        } else {
            if (findActive <= 1) findTotal else findActive - 1
        }
    }

    fun copyLink(url: String, label: String) {
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Link", url))
            message = label
        } catch (_: Throwable) {
            message = "Could not copy link"
        }
    }

    fun shareLink(url: String, subject: String = "") {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, url)
            }
            context.startActivity(Intent.createChooser(send, "Share link"))
        } catch (_: Throwable) {
            copyLink(url, "Could not open share sheet — link copied")
        }
    }

    fun startDownload(url: String, userAgent: String?, contentDisposition: String?, mimetype: String?, referer: String) {
        try {
            var filename = URLUtil.guessFileName(url, contentDisposition, mimetype)
            filename = filename.replace('/', '_').replace('\\', '_').trim().ifEmpty { "download" }
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(Uri.parse(url))
            val cookie = CookieManager.getInstance().getCookie(url)
            if (!cookie.isNullOrEmpty()) request.addRequestHeader("Cookie", cookie)
            if (referer.isNotBlank()) request.addRequestHeader("Referer", referer)
            if (!userAgent.isNullOrEmpty()) request.addRequestHeader("User-Agent", userAgent)
            if (!mimetype.isNullOrEmpty()) request.setMimeType(mimetype)
            request.setTitle(filename)
            request.setDescription(StreamDetector.hostOf(url))
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            request.setAllowedOverMetered(true)
            request.setAllowedOverRoaming(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Nookstead/" + filename)
            } else {
                request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, filename)
            }
            dm.enqueue(request)
            message = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "Download started: Downloads/Nookstead/$filename"
            } else {
                "Download started: $filename"
            }
        } catch (e: Throwable) {
            message = "Could not start download: " + (e.message ?: "unknown error")
        }
    }

    fun playDirect(url: String, type: String) {
        scope.launch {
            try {
                val channel = state.upsertBrowserStream(
                    url = url,
                    title = StreamDetector.defaultTitleFor(url, type),
                    type = type,
                    pageUrl = "",
                    source = "address"
                )
                playChannel.value(channel.id)
            } catch (e: Throwable) {
                message = e.message ?: "Could not play that link"
            }
        }
    }

    fun updateActiveNormalIndex() {
        val normal = tabs.filter { !it.private }
        val idx = normal.indexOfFirst { it.id == activeTabId }
        if (idx >= 0) activeNormalIndex = idx
    }

    fun persistTabs() {
        if (tabs.isEmpty()) return
        val normal = tabs.filter { !it.private }
        if (normal.isEmpty()) {
            BrowserStore.clearTabs(context)
            BrowserStore.setLastUrl(context, "")
            return
        }
        val snapshots = normal.map { t ->
            val url = if (t.atHome) "" else t.currentUrl.ifBlank { t.holder.pageUrl }
            BrowserTabSnapshot(url = url, title = if (url.isBlank()) "" else t.title)
        }
        val idx = normal.indexOfFirst { it.id == activeTabId }
        if (idx >= 0) activeNormalIndex = idx
        BrowserStore.saveTabs(context, snapshots, activeNormalIndex.coerceIn(0, normal.size - 1))
    }

    fun createTab(private: Boolean): BrowserTab {
        val id = nextTabId[0]++
        val holder = BrowserHolder()
        val wv = WebView(context)
        val tab = BrowserTab(id = id, private = private, holder = holder, webView = wv)
        wv.apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = true
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                loadWithOverviewMode = true
                useWideViewPort = true
                builtInZoomControls = true
                displayZoomControls = false
                cacheMode = WebSettings.LOAD_DEFAULT
                if (desktopMode) userAgentString = DESKTOP_UA
            }
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
            addJavascriptInterface(object {
                @JavascriptInterface
                fun onStream(url: String?, contentType: String?, source: String?) {
                    val u = url ?: return
                    val ct = contentType.orEmpty()
                    val src = source.orEmpty()
                    main.post { handleStreamFound(tab, u, ct, src) }
                }

                @JavascriptInterface
                fun onPopup(url: String?) {
                    val u = url.orEmpty()
                    main.post { handlePopupBlocked(tab, u) }
                }
            }, "Nookstead")
            setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                if (tab.id == activeTabId) {
                    findTotal = numberOfMatches
                    findActive = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
                }
            }
            setOnLongClickListener { v ->
                val web = v as? WebView ?: return@setOnLongClickListener false
                val hit = web.hitTestResult
                val extra = hit.extra?.trim().orEmpty()
                when (hit.type) {
                    WebView.HitTestResult.SRC_ANCHOR_TYPE,
                    WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                    WebView.HitTestResult.IMAGE_TYPE -> {
                        if (StreamDetector.isHttp(extra)) {
                            linkDialog = extra
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
            try {
                val cookieManager = CookieManager.getInstance()
                cookieManager.setAcceptCookie(true)
                cookieManager.setAcceptThirdPartyCookies(this, !private)
            } catch (_: Throwable) {
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    if (url == null) return
                    updateNav(tab)
                    if (url.startsWith("about:")) return
                    tab.atHome = false
                    val base = StreamDetector.stripFragment(url)
                    val newDocument = base != StreamDetector.stripFragment(tab.holder.pageUrl)
                    if (newDocument) {
                        tab.holder.session.clear()
                        tab.holder.pageTitle = ""
                        tab.title = ""
                        tab.candidates = emptyList()
                        tab.panelDismissed = false
                        if (tab.id == activeTabId) closeFind()
                    }
                    tab.holder.pageUrl = url
                    tab.holder.session.setPage(tab.holder.pageUrl, tab.holder.pageTitle)
                    tab.currentUrl = url
                    if (tab.id == activeTabId) {
                        if (!tab.private) urlChanged.value(url)
                        if (!addressFocused) address = TextFieldValue(url, TextRange(url.length))
                        message = null
                    }
                    if (!tab.private && tab.id == activeTabId) BrowserStore.setLastUrl(context, url)
                    tab.loading = true
                    tab.progress = 0
                    tab.error = null
                    tab.blocked = 0
                    if (!tab.private) persistTabs()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    updateNav(tab)
                    if (url.isNullOrEmpty() || url.startsWith("about:")) {
                        // Home pane is shown for about:blank and an untouched tab.
                        tab.atHome = true
                        tab.currentUrl = ""
                        tab.title = ""
                        tab.loading = false
                        tab.progress = 100
                        tab.candidates = emptyList()
                        if (tab.id == activeTabId) {
                            if (!addressFocused) address = TextFieldValue("")
                            if (!tab.private) {
                                urlChanged.value("")
                                BrowserStore.setLastUrl(context, "")
                            }
                        }
                        if (!tab.private) persistTabs()
                        return
                    }
                    tab.atHome = false
                    tab.loading = false
                    tab.progress = 100
                    tab.holder.pageUrl = url
                    tab.currentUrl = url
                    if (tab.id == activeTabId) {
                        if (!addressFocused) address = TextFieldValue(url, TextRange(url.length))
                        if (!tab.private) urlChanged.value(url)
                    }
                    if (!tab.private) {
                        if (tab.id == activeTabId) BrowserStore.setLastUrl(context, url)
                        BrowserStore.addHistory(context, url, tab.holder.pageTitle)
                        if (tab.id == activeTabId) recent = BrowserStore.history(context)
                    }
                    tab.holder.session.setPage(tab.holder.pageUrl, tab.holder.pageTitle)
                    injectHooks(tab)
                    refreshCandidates(tab)
                    if (!tab.private) persistTabs()
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, webError: WebResourceError?) {
                    if (request?.isForMainFrame == true) {
                        tab.loading = false
                        val desc = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                            webError?.description?.toString()
                        } else {
                            null
                        }
                        tab.error = "Couldn't load page: " + (desc ?: "network error")
                    }
                }

                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                    if (request?.isForMainFrame == true && errorResponse != null && errorResponse.statusCode >= 400) {
                        tab.loading = false
                        tab.error = "Page returned HTTP ${errorResponse.statusCode} ${errorResponse.reasonPhrase.orEmpty()}".trim()
                    }
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return true
                    val redirected = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                        request.isRedirect()
                    } else {
                        false
                    }
                    return handleNavigation(tab, uri.toString(), request.hasGesture(), redirected)
                }

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    return handleNavigation(tab, url.orEmpty(), true, false)
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    val url = uri.toString()
                    val lower = url.lowercase(Locale.ROOT)
                    if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null
                    if (request.isForMainFrame) return null // never block top-level documents here
                    val headers = try {
                        request.requestHeaders
                    } catch (_: Throwable) {
                        null
                    }
                    val accept = headers?.get("Accept")
                    val dest = headers?.get("Sec-Fetch-Dest")
                    val xrw = headers?.get("X-Requested-With")
                    val rtype = StreamDetector.resourceTypeFor(url, accept, dest, xrw, false)
                    val blocker = ads.blocker
                    if (blocker != null && blocker.shouldBlock(url, tab.holder.pageUrl, rtype)) {
                        bumpBlocked(tab)
                        return blockedResponse()
                    }
                    val stype = StreamDetector.classify(url, "")
                    if (StreamDetector.isPlayable(stype)) {
                        main.post { handleStreamFound(tab, url, "", "network") }
                    } else if (rtype == AdBlocker.T_MEDIA) {
                        // <video>/<audio> requests may use extensionless or tokenized URLs.
                        main.post { handleStreamFound(tab, url, "", "network-media") }
                    }
                    return null
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    tab.progress = newProgress.coerceIn(0, 100)
                    tab.loading = newProgress < 100
                    updateNav(tab)
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    val t = title?.trim().orEmpty()
                    tab.holder.pageTitle = t
                    tab.holder.session.updatePageTitle(t)
                    if (t.isNotEmpty()) tab.title = t
                    if (t.isNotEmpty() && tab.holder.pageUrl.isNotBlank() && !tab.private) {
                        BrowserStore.updateHistoryTitle(context, tab.holder.pageUrl, t)
                        if (tab.id == activeTabId) recent = BrowserStore.history(context)
                    }
                    if (!tab.holder.session.isEmpty) refreshCandidates(tab)
                    if (t.isNotEmpty() && !tab.private) persistTabs()
                }

                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    // Ad-heavy pages abuse alert() popups; suppress them and count as blocked popups.
                    result?.confirm()
                    bumpBlocked(tab)
                    return true
                }

                override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                    request?.deny()
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: android.webkit.GeolocationPermissions.Callback?
                ) {
                    callback?.invoke(origin, false, false)
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                val ct = mimetype.orEmpty()
                val type = StreamDetector.classify(url, ct)
                if (StreamDetector.isPlayable(type)) {
                    main.post {
                        val result = tab.holder.session.add(url, ct, "download")
                        val candidate = result.candidate
                        if (candidate != null) {
                            refreshCandidates(tab)
                            saveCandidate(candidate, thenPlay = true)
                        }
                    }
                } else if (StreamDetector.isHttp(url)) {
                    main.post { startDownload(url, userAgent, contentDisposition, ct, tab.holder.pageUrl) }
                } else {
                    main.post { message = "Download links aren't supported here" }
                }
            }
        }
        return tab
    }

    fun destroyTab(tab: BrowserTab) {
        try {
            tab.webView.stopLoading()
            tab.webView.removeJavascriptInterface("Nookstead")
            (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
            tab.webView.destroy()
        } catch (_: Throwable) {
        }
    }

    fun activate(next: BrowserTab) {
        closeFind()
        focusManager.clearFocus()
        activeTabId = next.id
        addressFocused = false
        val u = if (next.atHome) "" else next.currentUrl
        address = TextFieldValue(u, TextRange(u.length))
        if (next.private) {
            urlChanged.value("")
        } else {
            urlChanged.value(u)
            if (u.isNotBlank()) BrowserStore.setLastUrl(context, u)
        }
        updateActiveNormalIndex()
        persistTabs()
    }

    fun switchTab(id: Long) {
        if (id == activeTabId) return
        val next = tabs.firstOrNull { it.id == id } ?: return
        activate(next)
    }

    fun addTab(private: Boolean, url: String? = null) {
        if (tabs.size >= MAX_TABS) {
            message = "Tab limit reached ($MAX_TABS tabs)"
            return
        }
        val target = url?.trim()?.takeIf { it.isNotEmpty() }?.let { browserTarget(it, searchEngine) }
        if (target != null) {
            val type = StreamDetector.classify(target, "")
            if (StreamDetector.isPlayable(type)) {
                playDirect(target, type)
                return
            }
        }
        val created = createTab(private)
        if (target != null) {
            created.atHome = false
            created.currentUrl = target
            created.loading = true
            try {
                created.webView.loadUrl(target)
            } catch (_: Throwable) {
            }
        }
        tabs.add(created)
        activate(created)
    }

    fun clearPrivateSession() {
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
            WebStorage.getInstance().deleteAllData()
        } catch (_: Throwable) {
        }
        message = "Private session ended — cookies cleared"
    }

    fun closeTab(id: Long) {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return
        val closing = tabs[index]
        val wasActive = closing.id == activeTabId
        if (wasActive) {
            closeFind()
            focusManager.clearFocus()
        }
        tabs.removeAt(index)
        destroyTab(closing)
        val closedLastPrivate = closing.private && tabs.none { it.private }
        if (tabs.isEmpty()) {
            val fresh = createTab(false)
            tabs.add(fresh)
            activeTabId = fresh.id
            addressFocused = false
            address = TextFieldValue("")
            urlChanged.value("")
            activeNormalIndex = 0
            persistTabs()
        } else if (wasActive) {
            val next = tabs.getOrNull(index) ?: tabs.last()
            activate(next)
        } else {
            updateActiveNormalIndex()
            persistTabs()
        }
        if (closedLastPrivate) clearPrivateSession()
    }

    fun closeAllTabs() {
        val old = tabs.toList()
        val hadPrivate = old.any { it.private }
        closeFind()
        focusManager.clearFocus()
        tabs.clear()
        old.forEach { destroyTab(it) }
        val fresh = createTab(false)
        tabs.add(fresh)
        activeTabId = fresh.id
        activeNormalIndex = 0
        addressFocused = false
        address = TextFieldValue("")
        urlChanged.value("")
        BrowserStore.setLastUrl(context, "")
        tabOverviewOpen = false
        persistTabs()
        if (hadPrivate) {
            clearPrivateSession()
        } else {
            message = "All tabs closed"
        }
    }

    fun goHome() {
        val tab = currentTab() ?: return
        tabOverviewOpen = false
        closeFind()
        focusManager.clearFocus()
        tab.error = null
        tab.panelDismissed = false
        val wasHome = tab.atHome
        tab.atHome = true
        tab.currentUrl = ""
        tab.title = ""
        tab.candidates = emptyList()
        tab.holder.session.clear()
        tab.holder.pageUrl = ""
        tab.holder.pageTitle = ""
        tab.loading = false
        tab.progress = 0
        address = TextFieldValue("")
        addressFocused = false
        urlChanged.value("")
        if (!tab.private) BrowserStore.setLastUrl(context, "")
        if (!wasHome) {
            try {
                tab.webView.stopLoading()
                tab.webView.loadUrl("about:blank")
            } catch (_: Throwable) {
            }
        }
        persistTabs()
    }

    fun clearBrowsingData() {
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
            WebStorage.getInstance().deleteAllData()
        } catch (_: Throwable) {
        }
        try {
            tabs.forEach { t ->
                t.webView.clearCache(true)
                t.webView.clearHistory()
                t.webView.clearFormData()
            }
        } catch (_: Throwable) {
        }
        BrowserStore.clearHistory(context)
        BrowserStore.clearTabs(context)
        recent = emptyList()
        tabOverviewOpen = false
        closeFind()
        focusManager.clearFocus()
        val old = tabs.toList()
        tabs.clear()
        old.forEach { destroyTab(it) }
        val fresh = createTab(false)
        tabs.add(fresh)
        activeTabId = fresh.id
        activeNormalIndex = 0
        addressFocused = false
        address = TextFieldValue("")
        urlChanged.value("")
        message = "Browser data cleared"
    }

    fun toggleBookmark() {
        val tab = currentTab() ?: return
        val u = tab.currentUrl.trim()
        if (u.isBlank()) {
            message = "Open a page first"
            return
        }
        if (BrowserStore.bookmarks(context).any { it.url == u }) {
            BrowserStore.removeBookmark(context, u)
            message = "Bookmark removed"
        } else {
            val title = tab.title.ifBlank { StreamDetector.hostOf(u) }
            BrowserStore.addBookmark(context, BrowserBookmark(u, title))
            message = "Bookmarked: $title"
        }
        bookmarks = BrowserStore.bookmarks(context)
    }

    fun toggleDesktop() {
        desktopMode = !desktopMode
        BrowserStore.setDesktopMode(context, desktopMode)
        tabs.forEach { t ->
            try {
                val s = t.webView.settings
                s.userAgentString = if (desktopMode) DESKTOP_UA else null
                s.useWideViewPort = true
                s.loadWithOverviewMode = true
            } catch (_: Throwable) {
            }
        }
        message = if (desktopMode) "Desktop site on" else "Desktop site off"
        val tab = currentTab()
        if (tab != null && !tab.atHome) {
            try {
                tab.webView.reload()
            } catch (_: Throwable) {
            }
        }
    }

    fun sharePage() {
        val tab = currentTab() ?: return
        val u = tab.currentUrl.trim()
        if (u.isBlank()) return
        shareLink(u, tab.title.ifBlank { StreamDetector.hostOf(u) })
    }

    fun openExternal() {
        val tab = currentTab() ?: return
        val u = tab.currentUrl.trim()
        if (u.isBlank()) return
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)))
        } catch (_: Throwable) {
            message = "No browser app available"
        }
    }

    fun openUrl(url: String) {
        val tab = currentTab() ?: return
        val target = browserTarget(url, searchEngine) ?: return
        tabOverviewOpen = false
        tab.error = null
        message = null
        focusManager.clearFocus()
        val type = StreamDetector.classify(target, "")
        if (StreamDetector.isPlayable(type)) {
            playDirect(target, type)
        } else {
            tab.atHome = false
            address = TextFieldValue(target, TextRange(target.length))
            addressFocused = false
            tab.webView.loadUrl(target)
        }
    }

    fun goFromAddressBar() {
        val raw = address.text.trim()
        if (raw.isEmpty()) return
        val target = browserTarget(raw, searchEngine)
        if (target == null) {
            message = "Enter a valid web address or search"
            return
        }
        val tab = currentTab() ?: return
        tabOverviewOpen = false
        tab.error = null
        message = null
        focusManager.clearFocus()
        val type = StreamDetector.classify(target, "")
        if (StreamDetector.isPlayable(type)) {
            playDirect(target, type)
        } else {
            tab.atHome = false
            address = TextFieldValue(target, TextRange(target.length))
            addressFocused = false
            tab.webView.loadUrl(target)
        }
    }

    // First composition: restore saved tabs (or a last page / shared URL) and
    // handle direct stream URLs passed in from shares.
    LaunchedEffect(Unit) {
        val saved = BrowserStore.tabs(context)
        val savedActive = BrowserStore.activeTabIndex(context)
        val startRaw = initialUrl?.trim().orEmpty()
        val startTarget = if (startRaw.isNotEmpty()) browserTarget(startRaw, searchEngine) else null
        val startType = if (startTarget != null) StreamDetector.classify(startTarget, "") else ""
        val startIsStream = startTarget != null && StreamDetector.isPlayable(startType)
        if (startIsStream && startTarget != null) {
            playDirect(startTarget, startType)
        }
        saved.take(MAX_TABS).forEach { snap ->
            val t = createTab(false)
            tabs.add(t)
            if (snap.url.isNotBlank()) {
                t.atHome = false
                t.currentUrl = snap.url
                t.title = snap.title
                t.holder.pageUrl = snap.url
                t.loading = true
                try {
                    t.webView.loadUrl(snap.url)
                } catch (_: Throwable) {
                }
            }
        }
        var chosen: BrowserTab? = null
        if (startTarget != null && !startIsStream) {
            val existing = tabs.firstOrNull {
                it.currentUrl == startTarget || it.holder.pageUrl == startTarget
            }
            if (existing != null) {
                chosen = existing
            } else {
                if (tabs.size >= MAX_TABS) {
                    val drop = tabs.removeAt(0)
                    destroyTab(drop)
                }
                val t = createTab(false)
                tabs.add(t)
                t.atHome = false
                t.currentUrl = startTarget
                t.loading = true
                try {
                    t.webView.loadUrl(startTarget)
                } catch (_: Throwable) {
                }
                chosen = t
            }
        }
        if (tabs.isEmpty()) {
            val t = createTab(false)
            tabs.add(t)
            val last = if (saved.isEmpty()) BrowserStore.lastUrl(context) else ""
            if (last.isNotBlank() && !startIsStream) {
                t.atHome = false
                t.currentUrl = last
                t.loading = true
                try {
                    t.webView.loadUrl(last)
                } catch (_: Throwable) {
                }
            }
            chosen = t
        }
        val active = chosen ?: tabs[savedActive.coerceIn(0, tabs.size - 1)]
        activeTabId = active.id
        addressFocused = false
        if (active.atHome) {
            address = TextFieldValue("")
        } else {
            val u = active.currentUrl
            address = TextFieldValue(u, TextRange(u.length))
            if (!active.private) urlChanged.value(u)
        }
        updateActiveNormalIndex()
        persistTabs()
    }

    DisposableEffect(Unit) {
        onDispose {
            val hadPrivate = tabs.any { it.private }
            try {
                persistTabs()
            } catch (_: Throwable) {
            }
            tabs.toList().forEach { destroyTab(it) }
            tabs.clear()
            if (hadPrivate) {
                try {
                    val cm = CookieManager.getInstance()
                    cm.removeAllCookies(null)
                    cm.flush()
                    WebStorage.getInstance().deleteAllData()
                } catch (_: Throwable) {
                }
            }
        }
    }

    DisposableEffect(ads) {
        ads.setListener(object : AdBlockManager.Listener {
            override fun onAdBlockState(status: String?, updating: Boolean) {
                if (!status.isNullOrEmpty()) adStatus = status
            }
        })
        ads.start()
        onDispose { ads.setListener(null) }
    }

    LaunchedEffect(message) {
        val shown = message ?: return@LaunchedEffect
        delay(4000)
        if (message == shown) message = null
    }

    LaunchedEffect(findOpen) {
        if (findOpen) {
            delay(60)
            try {
                findFocus.requestFocus()
            } catch (_: Throwable) {
            }
        }
    }

    LaunchedEffect(findOpen, findQuery) {
        if (!findOpen) return@LaunchedEffect
        val q = findQuery
        val wv = activeWebView() ?: return@LaunchedEffect
        if (q.isEmpty()) {
            try {
                wv.clearMatches()
            } catch (_: Throwable) {
            }
            findTotal = 0
            findActive = 0
        } else {
            delay(250)
            try {
                wv.findAllAsync(q)
            } catch (_: Throwable) {
            }
        }
    }

    BackHandler {
        val t = currentTab()
        when {
            tabOverviewOpen -> tabOverviewOpen = false
            findOpen -> closeFind()
            t != null && t.webView.canGoBack() -> t.webView.goBack()
            else -> onBack()
        }
    }

    val tab = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()
    if (tab == null) {
        Box(Modifier.fillMaxSize())
        return
    }

    val pageReady = !tab.atHome && tab.currentUrl.isNotBlank()
    val bookmarked = pageReady && bookmarks.any { it.url == tab.currentUrl }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = onBack,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
            ) { Text("‹ Library") }
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { focusState ->
                        val nowFocused = focusState.isFocused
                        if (nowFocused && !addressFocused) {
                            address = address.copy(selection = TextRange(0, address.text.length))
                        }
                        addressFocused = nowFocused
                    },
                singleLine = true,
                placeholder = {
                    Text(
                        if (tab.private) "Private search or address" else "Search or address",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                textStyle = MaterialTheme.typography.bodyMedium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { goFromAddressBar() })
            )
            Spacer(Modifier.width(4.dp))
            Button(
                onClick = { goFromAddressBar() },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) { Text("Go") }
            Box {
                TextButton(
                    onClick = { menuOpen = true },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                ) { Text("⋮", style = MaterialTheme.typography.titleLarge) }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("New tab") },
                        onClick = {
                            menuOpen = false
                            addTab(false)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("New private tab") },
                        onClick = {
                            menuOpen = false
                            addTab(true)
                        }
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(if (desktopMode) "✓ Desktop site" else "Desktop site") },
                        onClick = {
                            menuOpen = false
                            toggleDesktop()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Search engine: ${searchEngine.label}") },
                        onClick = {
                            menuOpen = false
                            searchDialogOpen = true
                        }
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                if (pageReady && quickLinks.any { it.url == tab.currentUrl }) "✓ In quick links"
                                else "Add page to quick links"
                            )
                        },
                        enabled = pageReady,
                        onClick = {
                            menuOpen = false
                            val u = tab.currentUrl.trim()
                            if (u.isNotBlank()) {
                                BrowserStore.addQuickLink(
                                    context,
                                    BrowserQuickLink(u, tab.title.ifBlank { StreamDetector.hostOf(u) })
                                )
                                quickLinks = BrowserStore.quickLinks(context)
                                message = "Added to quick links"
                            }
                        }
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("Share page") },
                        enabled = pageReady,
                        onClick = {
                            menuOpen = false
                            sharePage()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Open in external browser") },
                        enabled = pageReady,
                        onClick = {
                            menuOpen = false
                            openExternal()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Copy page link") },
                        enabled = pageReady,
                        onClick = {
                            menuOpen = false
                            copyLink(tab.currentUrl, "Page link copied")
                        }
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("Refresh ad lists") },
                        onClick = {
                            menuOpen = false
                            ads.refresh()
                            message = "Refreshing ad lists (EasyList + EasyPrivacy)…"
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Clear browsing data") },
                        onClick = {
                            menuOpen = false
                            confirmClear = true
                        }
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            NavButton("◀", enabled = tab.canGoBack) {
                tabOverviewOpen = false
                tab.webView.goBack()
            }
            NavButton("▶", enabled = tab.canGoForward) {
                tabOverviewOpen = false
                tab.webView.goForward()
            }
            NavButton(
                if (tab.loading) "✕" else "⟳",
                enabled = tab.loading || pageReady
            ) {
                tabOverviewOpen = false
                if (tab.loading) {
                    tab.webView.stopLoading()
                    tab.loading = false
                } else {
                    tab.error = null
                    tab.webView.reload()
                }
            }
            NavButton("⌂", enabled = !tab.atHome) { goHome() }
            NavButton(
                if (bookmarked) "★" else "☆",
                enabled = pageReady,
                highlighted = bookmarked
            ) { toggleBookmark() }
            NavButton("Find", enabled = pageReady) {
                if (!tab.atHome && tab.currentUrl.isNotBlank()) {
                    tabOverviewOpen = false
                    findOpen = true
                }
            }
            Spacer(Modifier.weight(1f))
            TabSwitcherButton(
                count = tabs.size,
                privateActive = tab.private,
                active = tabOverviewOpen,
                onClick = { tabOverviewOpen = !tabOverviewOpen }
            )
        }

        if (findOpen) {
            val findLabel = when {
                findQuery.isEmpty() -> ""
                findTotal == 0 -> "No matches"
                else -> "$findActive/$findTotal"
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.weight(1f).height(40.dp)
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (findQuery.isEmpty()) {
                            Text(
                                "Find in page",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        BasicTextField(
                            value = findQuery,
                            onValueChange = { findQuery = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { stepFind(true) }),
                            modifier = Modifier.fillMaxWidth().focusRequester(findFocus)
                        )
                    }
                }
                if (findLabel.isNotEmpty()) {
                    Text(
                        findLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                }
                TextButton(
                    onClick = { stepFind(false) },
                    enabled = findTotal > 0,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(40.dp)
                ) { Text("↑", style = MaterialTheme.typography.titleMedium) }
                TextButton(
                    onClick = { stepFind(true) },
                    enabled = findTotal > 0,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(40.dp)
                ) { Text("↓", style = MaterialTheme.typography.titleMedium) }
                TextButton(
                    onClick = { closeFind() },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.height(40.dp)
                ) { Text("✕", style = MaterialTheme.typography.titleMedium) }
            }
        }

        if (tab.loading) {
            val p = tab.progress
            if (p in 1..99) {
                LinearProgressIndicator(
                    progress = { p / 100f },
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp).height(3.dp)
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp).height(3.dp)
                )
            }
        }

        tab.error?.let { err ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f)
                )
                if (!tab.atHome) {
                    TextButton(
                        onClick = {
                            tab.error = null
                            tab.webView.reload()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp)
                    ) { Text("Retry", style = MaterialTheme.typography.labelMedium) }
                }
            }
        }
        message?.let { msg ->
            Text(
                msg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 2.dp)
            )
        }

        if (tab.candidates.isNotEmpty() && !tab.panelDismissed) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (tab.candidates.size == 1) "Stream found" else "Streams found (${tab.candidates.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { tab.panelDismissed = true }) { Text("Hide") }
                    }
                    Column(
                        modifier = Modifier
                            .heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        tab.candidates.forEachIndexed { index, candidate ->
                            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            CandidateRow(
                                candidate = candidate,
                                title = candidateTitle(candidate),
                                saved = state.library.channels.any { channel ->
                                    channel.deletedAt == null &&
                                        (channel.url == candidate.url ||
                                            Schema.normalizeUrl(channel.url) == Schema.normalizeUrl(candidate.url))
                                },
                                onPlay = {
                                    val fresh = tab.holder.session.get(candidate.key) ?: candidate
                                    saveCandidate(fresh, thenPlay = true)
                                },
                                onSave = {
                                    val fresh = tab.holder.session.get(candidate.key) ?: candidate
                                    saveCandidate(fresh, thenPlay = false)
                                },
                                onCopy = {
                                    val fresh = tab.holder.session.get(candidate.key) ?: candidate
                                    copyLink(fresh.url, "Link copied")
                                }
                            )
                        }
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(top = 6.dp)
        ) {
            key(tab.id) {
                AndroidView(
                    factory = { tab.webView },
                    modifier = Modifier.fillMaxSize(),
                    onRelease = { view ->
                        (view.parent as? ViewGroup)?.removeView(view)
                    }
                )
            }
            if (tabOverviewOpen) {
                TabOverview(
                    tabs = tabs,
                    activeId = tab.id,
                    onSelect = { id ->
                        tabOverviewOpen = false
                        switchTab(id)
                    },
                    onClose = { id -> closeTab(id) },
                    onNewTab = {
                        tabOverviewOpen = false
                        addTab(false)
                    },
                    onNewPrivateTab = {
                        tabOverviewOpen = false
                        addTab(true)
                    },
                    onCloseAll = { closeAllTabs() },
                    modifier = Modifier.fillMaxSize()
                )
            } else if (tab.atHome) {
                BrowserHomePane(
                    bookmarks = bookmarks,
                    quickLinks = quickLinks,
                    history = if (tab.private) emptyList() else recent,
                    privateMode = tab.private,
                    onOpen = { url -> openUrl(url) },
                    onRemoveBookmark = { url ->
                        BrowserStore.removeBookmark(context, url)
                        bookmarks = BrowserStore.bookmarks(context)
                        message = "Bookmark removed"
                    },
                    onRemoveQuickLink = { url ->
                        BrowserStore.removeQuickLink(context, url)
                        quickLinks = BrowserStore.quickLinks(context)
                        message = "Quick link removed"
                    },
                    onClearHistory = {
                        BrowserStore.clearHistory(context)
                        recent = emptyList()
                        message = "History cleared"
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                adStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                "${tab.blocked} blocked",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear browsing data?") },
            text = {
                Text(
                    "Clears cookies, site storage, cache, open tabs and browsing history used by the in-app browser. " +
                        "Bookmarks, quick links, saved channels and desktop pairing are kept."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    clearBrowsingData()
                }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            }
        )
    }

    if (searchDialogOpen) {
        AlertDialog(
            onDismissRequest = { searchDialogOpen = false },
            title = { Text("Search engine") },
            text = {
                Column {
                    SearchEngine.entries.forEach { engine ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    searchEngine = engine
                                    BrowserStore.setSearchEngine(context, engine)
                                    searchDialogOpen = false
                                    message = "Search engine: ${engine.label}"
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = searchEngine == engine, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(engine.label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { searchDialogOpen = false }) { Text("Close") }
            }
        )
    }

    linkDialog?.let { link ->
        val linkType = StreamDetector.classify(link, "")
        val linkPlayable = StreamDetector.isPlayable(linkType)
        AlertDialog(
            onDismissRequest = { linkDialog = null },
            title = { Text("Link") },
            text = {
                Column {
                    Text(
                        link,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    LinkAction("Open") {
                        linkDialog = null
                        openUrl(link)
                    }
                    LinkAction("Open in new tab") {
                        linkDialog = null
                        addTab(false, link)
                    }
                    LinkAction("Open in private tab") {
                        linkDialog = null
                        addTab(true, link)
                    }
                    LinkAction("Copy link") {
                        linkDialog = null
                        copyLink(link, "Link copied")
                    }
                    LinkAction("Share link") {
                        linkDialog = null
                        shareLink(link)
                    }
                    LinkAction("Add to quick links") {
                        linkDialog = null
                        BrowserStore.addQuickLink(
                            context,
                            BrowserQuickLink(link, StreamDetector.hostOf(link))
                        )
                        quickLinks = BrowserStore.quickLinks(context)
                        message = "Added to quick links"
                    }
                    LinkAction(if (linkPlayable) "Play stream" else "Download link") {
                        linkDialog = null
                        if (linkPlayable) {
                            playDirect(link, linkType)
                        } else {
                            startDownload(
                                link,
                                null,
                                null,
                                null,
                                currentTab()?.holder?.pageUrl.orEmpty()
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { linkDialog = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun TabSwitcherButton(
    count: Int,
    privateActive: Boolean,
    active: Boolean,
    onClick: () -> Unit
) {
    val bg = when {
        privateActive -> MaterialTheme.colorScheme.tertiaryContainer
        active -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val fg = when {
        privateActive -> MaterialTheme.colorScheme.onTertiaryContainer
        active -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val borderColor = when {
        active && privateActive -> MaterialTheme.colorScheme.tertiary
        active -> MaterialTheme.colorScheme.primary
        privateActive -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = bg,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier.widthIn(min = 36.dp).height(36.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                count.coerceAtMost(99).toString(),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = fg
            )
        }
    }
}

@Composable
private fun TabOverview(
    tabs: List<BrowserTab>,
    activeId: Long,
    onSelect: (Long) -> Unit,
    onClose: (Long) -> Unit,
    onNewTab: () -> Unit,
    onNewPrivateTab: () -> Unit,
    onCloseAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interaction = remember { MutableInteractionSource() }
    val normal = tabs.filter { !it.private }
    val privates = tabs.filter { it.private }
    Surface(
        modifier = modifier.clickable(
            interactionSource = interaction,
            indication = null
        ) { /* consume taps so the WebView underneath is not touched */ },
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 4.dp, vertical = 6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Tabs",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    tabs.size.toString(),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onCloseAll) { Text("Close all") }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                if (normal.isNotEmpty()) {
                    Text(
                        "OPEN TABS",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 6.dp)
                    )
                    TabGrid(normal, activeId, onSelect, onClose)
                }
                if (privates.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "PRIVATE TABS",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "not saved · cookies cleared on close",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    TabGrid(privates, activeId, onSelect, onClose)
                }
                if (tabs.isEmpty()) {
                    Text(
                        "No tabs open",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onNewTab,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp)
                ) { Text("+ New tab", maxLines = 1) }
                OutlinedButton(
                    onClick = onNewPrivateTab,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.tertiary
                    )
                ) { Text("+ Private tab", maxLines = 1) }
            }
        }
    }
}

@Composable
private fun TabGrid(
    list: List<BrowserTab>,
    activeId: Long,
    onSelect: (Long) -> Unit,
    onClose: (Long) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        list.chunked(2).forEach { rowTabs ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                rowTabs.forEach { t ->
                    TabCard(
                        tab = t,
                        active = t.id == activeId,
                        onSelect = { onSelect(t.id) },
                        onClose = { onClose(t.id) },
                        modifier = Modifier.weight(1f)
                    )
                }
                if (rowTabs.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun TabCard(
    tab: BrowserTab,
    active: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val borderColor = when {
        active && tab.private -> MaterialTheme.colorScheme.tertiary
        active -> MaterialTheme.colorScheme.primary
        tab.private -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    val bg = when {
        active && tab.private -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
        active -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        tab.private -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f)
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val title = when {
        tab.atHome -> "New tab"
        tab.title.isNotBlank() -> tab.title
        tab.currentUrl.isNotBlank() -> StreamDetector.hostOf(tab.currentUrl)
        else -> "New tab"
    }
    val subtitle = if (tab.atHome) "Home" else StreamDetector.hostOf(tab.currentUrl)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bg,
        border = BorderStroke(if (active) 2.dp else 1.dp, borderColor),
        modifier = modifier.height(118.dp)
    ) {
        Box(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(onClick = onSelect)
                    .padding(start = 12.dp, top = 10.dp, end = 38.dp, bottom = 10.dp)
            ) {
                Row(
                    modifier = Modifier.height(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (tab.private) {
                        TabBadge(
                            text = "Private",
                            bg = MaterialTheme.colorScheme.tertiaryContainer,
                            fg = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        if (active) Spacer(Modifier.width(4.dp))
                    }
                    if (active) {
                        TabBadge(
                            text = "Active",
                            bg = MaterialTheme.colorScheme.primaryContainer,
                            fg = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.weight(1f))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .clickable(onClick = onClose)
            ) {
                Box(
                    modifier = Modifier.widthIn(min = 28.dp).height(28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "✕",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
private fun TabBadge(text: String, bg: Color, fg: Color) {
    Surface(shape = RoundedCornerShape(4.dp), color = bg) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
        )
    }
}

@Composable
private fun LinkAction(label: String, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 9.dp)
    )
}

@Composable
private fun NavButton(
    label: String,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    TextButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        modifier = Modifier.height(40.dp)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleMedium,
            color = when {
                !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
                highlighted -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurface
            }
        )
    }
}

@Composable
private fun BrowserHomePane(
    bookmarks: List<BrowserBookmark>,
    quickLinks: List<BrowserQuickLink>,
    history: List<BrowserHistoryEntry>,
    privateMode: Boolean,
    onOpen: (String) -> Unit,
    onRemoveBookmark: (String) -> Unit,
    onRemoveQuickLink: (String) -> Unit,
    onClearHistory: () -> Unit,
    modifier: Modifier = Modifier
) {
    val interaction = remember { MutableInteractionSource() }
    Surface(
        modifier = modifier.clickable(
            interactionSource = interaction,
            indication = null
        ) { /* consume taps so the blank WebView underneath is not touched */ },
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 4.dp, vertical = 8.dp)
        ) {
            Text(
                if (privateMode) "Private browsing" else "Start browsing",
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(4.dp))
            if (privateMode) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                ) {
                    Text(
                        "This private tab doesn't save pages to history, the tab restore list or the last-page pref. " +
                            "Cookies and site storage are cleared when you close the last private tab.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
            Text(
                "Search or type a web address above. Open a page and play a video — detected streams appear in the panel above so you can play and save them.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (quickLinks.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Text(
                    "QUICK LINKS",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                quickLinks.chunked(3).forEach { rowLinks ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowLinks.forEach { q ->
                            QuickLinkTile(
                                link = q,
                                onOpen = { onOpen(q.url) },
                                onRemove = { onRemoveQuickLink(q.url) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        repeat(3 - rowLinks.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            if (bookmarks.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "BOOKMARKS",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(2.dp))
                bookmarks.forEach { b ->
                    HomeRow(
                        title = b.title.ifBlank { StreamDetector.hostOf(b.url) },
                        subtitle = StreamDetector.hostOf(b.url),
                        onOpen = { onOpen(b.url) },
                        trailingLabel = "✕",
                        onTrailing = { onRemoveBookmark(b.url) }
                    )
                }
            }
            if (history.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "RECENT",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = onClearHistory,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp)
                    ) { Text("Clear", style = MaterialTheme.typography.labelMedium) }
                }
                history.take(12).forEach { h ->
                    HomeRow(
                        title = h.title.ifBlank { StreamDetector.hostOf(h.url) },
                        subtitle = StreamDetector.hostOf(h.url),
                        onOpen = { onOpen(h.url) }
                    )
                }
            }
            if (bookmarks.isEmpty() && history.isEmpty() && quickLinks.isEmpty()) {
                Spacer(Modifier.height(14.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(
                            "Tips",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "• Tap ☆ to bookmark a page; bookmarks, quick links and recent pages show up here.\n" +
                                "• Tap + for a new tab, or ⋮ for a new private tab, desktop site, quick links, sharing, refreshing ad lists and clearing browsing data.\n" +
                                "• Long-press any link on a page to open it in a new or private tab, copy, share, download or pin it as a quick link.\n" +
                                "• Streams are detected automatically while you browse; use the stream panel to play or save them.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickLinkTile(
    link: BrowserQuickLink,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.height(80.dp)
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .clickable(onClick = onOpen)
                    .padding(start = 10.dp, top = 8.dp, bottom = 8.dp, end = 2.dp)
            ) {
                Text(
                    link.title.ifBlank { StreamDetector.hostOf(link.url) },
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    StreamDetector.hostOf(link.url),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                "✕",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .clickable(onClick = onRemove)
                    .padding(8.dp)
            )
        }
    }
}

@Composable
private fun HomeRow(
    title: String,
    subtitle: String,
    onOpen: () -> Unit,
    trailingLabel: String? = null,
    onTrailing: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (trailingLabel != null && onTrailing != null) {
            TextButton(
                onClick = onTrailing,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.height(34.dp)
            ) { Text(trailingLabel, style = MaterialTheme.typography.labelMedium) }
        }
    }
}

@Composable
private fun CandidateRow(
    candidate: CaptureSession.Candidate,
    title: String,
    saved: Boolean,
    onPlay: () -> Unit,
    onSave: () -> Unit,
    onCopy: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Text(
                    candidate.type.ifEmpty { "STREAM" },
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF93C5FD),
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            candidate.url,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 4.dp)
        ) {
            Button(
                onClick = onPlay,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)
            ) { Text("▶ Play") }
            if (saved) {
                Text(
                    "Saved ✓",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            } else {
                Button(
                    onClick = onSave,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)
                ) { Text("Save") }
            }
            TextButton(onClick = onCopy) { Text("Copy") }
        }
    }
}
