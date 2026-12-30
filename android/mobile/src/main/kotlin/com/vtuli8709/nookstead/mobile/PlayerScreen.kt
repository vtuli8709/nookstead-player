package com.vtuli8709.nookstead.mobile

import android.content.pm.ActivityInfo
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.vtuli8709.nookstead.core.health.StreamUrlExpiry
import com.vtuli8709.nookstead.core.model.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Automatic recovery limits. A signed link is refreshed this many times per
// playback attempt before the user sees an error with a manual Retry, and a
// transient network error is retried this many times with a short backoff.
private const val MAX_LINK_REFRESHES = 2
private const val MAX_AUTO_RETRIES = 2
// Refresh a signed link 40s before its expiry and allow up to 35s for the
// source page to load its player and request a fresh manifest; the head-room
// means a slow page still finishes before the old link stops working.
private const val LINK_REFRESH_LEEWAY_MS = 40_000L
private const val LINK_REFRESH_TIMEOUT_MS = 35_000L

/**
 * Plays one channel with ExoPlayer. The player survives channel changes
 * (Prev/Next) and the picture-in-picture transition. Controls are our own
 * (tap to show/hide) so a single tap always reaches the buttons.
 */
@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    channel: Channel,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onClose: () -> Unit,
    onNext: () -> Unit,
    onPrev: () -> Unit,
    onRefreshUrl: (String, String) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activity = context.findActivity()
    val inPip = activity?.inPipState == true
    var lockEnabled by remember { mutableStateOf(false) }
    LaunchedEffect(lockEnabled) {
        val act = context.findActivity()
        if (act != null) {
            act.requestedOrientation = if (lockEnabled) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            if (lockEnabled) {
                act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }
    var error by remember { mutableStateOf<String?>(null) }
    var buffering by remember { mutableStateOf(true) }
    var slow by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(true) }
    var controlsVisible by remember { mutableStateOf(true) }
    var controlsTick by remember { mutableStateOf(0) }

    // Signed stream links (for example CricHD's ~10 minute tokens) expire even
    // while a channel is playing. These states drive automatic recovery:
    // re-open the channel's source page in an off-screen WebView, capture the
    // fresh link for the same manifest, and swap it into the library in place.
    val latestChannel by rememberUpdatedState(channel)
    // These are plain remember (not keyed) so the long-lived ExoPlayer
    // listener always sees the current values; they are reset explicitly
    // whenever the channel id changes (not when its URL is refreshed).
    var resolving by remember { mutableStateOf(false) }
    var resolveGeneration by remember { mutableStateOf(0) }
    var refreshAttempts by remember { mutableStateOf(0) }
    var refreshBlocking by remember { mutableStateOf(false) }
    var autoRetries by remember { mutableStateOf(0) }
    var statusNote by remember { mutableStateOf<String?>(null) }
    var preparedUrl by remember { mutableStateOf<String?>(null) }
    var pendingError by remember { mutableStateOf<PlaybackException?>(null) }
    var errorTick by remember { mutableStateOf(0) }
    var recoveryChannelId by remember { mutableStateOf(channel.id) }
    if (recoveryChannelId != channel.id) {
        recoveryChannelId = channel.id
        resolving = false
        resolveGeneration = 0
        refreshAttempts = 0
        refreshBlocking = false
        autoRetries = 0
        statusNote = null
        preparedUrl = null
        pendingError = null
    }

    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            playWhenReady = true
        }
    }
    val playerView = remember {
        PlayerView(context).apply {
            useController = false
            setEnableComposeSurfaceSyncWorkaround(true)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }

    fun preparePlayback(target: Channel) {
        preparedUrl = target.url
        error = null
        buffering = true
        slow = false
        statusNote = null
        // After ON_PAUSE paused playback, switching channels must resume; the
        // old source's playWhenReady=false lingered and left the new one frozen.
        player.playWhenReady = true
        android.util.Log.i("NooksteadPlayer", "loading " + target.id + " " + displayTitle(target))
        val headers = buildMap {
            if (target.referer.isNotEmpty()) put("Referer", target.referer)
            if (target.origin.isNotEmpty()) put("Origin", target.origin)
        }
        val dataSource = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("Nookstead-Player-Mobile/$APP_VERSION")
            .apply { if (headers.isNotEmpty()) setDefaultRequestProperties(headers) }

        val item = MediaItem.fromUri(target.url)
        val source = when (target.type.uppercase()) {
            "HLS" -> HlsMediaSource.Factory(dataSource).createMediaSource(item)
            "DASH" -> DashMediaSource.Factory(dataSource).createMediaSource(item)
            else -> ProgressiveMediaSource.Factory(dataSource).createMediaSource(item)
        }
        player.setMediaSource(source)
        player.prepare()
    }

    /**
     * Starts re-resolving the channel's signed link from its source page.
     * Returns false when the channel has no source page or its refresh
     * budget is used up, so callers fall back to a manual error.
     */
    fun startLinkRefresh(note: String, blocking: Boolean): Boolean {
        val target = latestChannel
        val page = target.pageUrl.trim()
        if (!page.startsWith("http://") && !page.startsWith("https://")) return false
        if (resolving || refreshAttempts >= MAX_LINK_REFRESHES) return false
        refreshAttempts++
        resolveGeneration++
        resolving = true
        refreshBlocking = blocking
        statusNote = note
        if (blocking) {
            error = null
            buffering = true
            slow = false
        }
        return true
    }

    fun retryPlayback() {
        // Clear the previous error state too; otherwise the error screen stays
        // on top of a retried stream that is actually loading again.
        error = null
        pendingError = null
        buffering = true
        slow = false
        statusNote = null
        autoRetries = 0
        refreshAttempts = 0
        val target = channel
        if (StreamUrlExpiry.isExpired(target.url, System.currentTimeMillis(), leewayMillis = LINK_REFRESH_LEEWAY_MS) &&
            startLinkRefresh("Stream link expired. Getting a fresh link…", blocking = true)
        ) {
            try {
                player.stop()
            } catch (_: Throwable) {
            }
            return
        }
        preparedUrl = target.url
        player.playWhenReady = true
        try {
            player.stop()
            player.prepare()
        } catch (_: Throwable) {
            error = "Could not restart playback. Close and open the channel again."
        }
    }

    DisposableEffect(Unit) {
        playerView.player = player
        player.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                // Recovery (link refresh or a short retry backoff) is decided
                // asynchronously so the listener itself stays cheap.
                buffering = false
                pendingError = e
                errorTick++
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                // stop() while waiting for a fresh link must keep the spinner
                // (and its "getting a fresh link" note) on screen.
                if (playbackState == Player.STATE_IDLE && resolving && statusNote != null) return
                buffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    error = null
                    slow = false
                    autoRetries = 0
                    refreshAttempts = 0
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }
        })
        onDispose {
            playerView.player = null
            player.release()
        }
    }

    // Leaving the player must always undo the lock's orientation and
    // keep-screen-on flags, even when the user closes the player while locked.
    DisposableEffect(Unit) {
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // System bars stay hidden app-wide (see MainActivity.applyImmersive);
    // the player only needs to keep the Home button shrinking into PiP.
    DisposableEffect(activity) {
        activity?.pipWanted = true
        onDispose { activity?.pipWanted = false }
    }

    // Loads when the composable attaches, when the channel changes, or when
    // the saved URL is refreshed. A link that is already expired (or about to
    // expire) is refreshed from its source page before we waste a request on it.
    LaunchedEffect(channel.id, channel.url) {
        val target = channel
        if (StreamUrlExpiry.isExpired(target.url, System.currentTimeMillis(), leewayMillis = LINK_REFRESH_LEEWAY_MS) &&
            startLinkRefresh("Stream link expired. Getting a fresh link…", blocking = true)
        ) {
            return@LaunchedEffect
        }
        preparePlayback(target)
    }

    // Reacts to ExoPlayer errors: expired/refused signed links are refreshed
    // from the source page, brief network hiccups are retried automatically,
    // and only a persistent failure surfaces the Retry / Back to library UI.
    LaunchedEffect(errorTick, channel.id) {
        val e = pendingError ?: return@LaunchedEffect
        pendingError = null
        val target = latestChannel
        val status = httpStatusOf(e)
        val tokenProblem = status == 401 || status == 403 || status == 410
        val expired = StreamUrlExpiry.isExpired(target.url, System.currentTimeMillis(), leewayMillis = LINK_REFRESH_LEEWAY_MS)
        val hasPage = run {
            val p = target.pageUrl.trim()
            p.startsWith("http://") || p.startsWith("https://")
        }
        if (hasPage && (tokenProblem || expired)) {
            if (resolving) {
                // A background refresh is already under way; wait for it
                // instead of failing on a link we know is being replaced.
                refreshBlocking = true
                error = null
                buffering = true
                slow = false
                try {
                    player.stop()
                } catch (_: Throwable) {
                }
                return@LaunchedEffect
            }
            if (startLinkRefresh("Stream link expired. Getting a fresh link…", blocking = true)) {
                try {
                    player.stop()
                } catch (_: Throwable) {
                }
                return@LaunchedEffect
            }
        }
        if (isTransientPlaybackError(e) && autoRetries < MAX_AUTO_RETRIES) {
            autoRetries++
            error = null
            buffering = true
            slow = false
            statusNote = "Connection interrupted. Reconnecting ($autoRetries/$MAX_AUTO_RETRIES)…"
            delay(if (autoRetries == 1) 1_500L else 4_000L)
            statusNote = null
            preparedUrl = target.url
            player.playWhenReady = true
            try {
                player.stop()
                player.prepare()
            } catch (_: Throwable) {
                error = "Could not restart playback. Close and open the channel again."
            }
            return@LaunchedEffect
        }
        statusNote = null
        buffering = false
        error = when {
            tokenProblem && hasPage && StreamUrlExpiry.expiresAtMillis(target.url) != null ->
                "This stream's temporary link expired and its source page didn't provide a fresh one. Tap Retry in a moment."
            tokenProblem && hasPage ->
                "The stream refused the link (HTTP $status). Tap Retry to fetch a fresh link from the channel's page."
            tokenProblem && StreamUrlExpiry.expiresAtMillis(target.url) != null ->
                "This stream's temporary link expired. Open the channel's page and save it again to get a new link."
            else -> friendlyPlaybackError(e)
        }
    }

    // While playing, refresh shortly before a signed link expires so playback
    // doesn't stall on a 403. Playback keeps running during the refresh; if it
    // fails, the normal error path above takes over once the link truly expires.
    LaunchedEffect(channel.id, channel.url, resolving) {
        if (resolving) return@LaunchedEffect
        val expiresAt = StreamUrlExpiry.expiresAtMillis(channel.url) ?: return@LaunchedEffect
        val waitMs = expiresAt - System.currentTimeMillis() - LINK_REFRESH_LEEWAY_MS
        if (waitMs <= 0L) return@LaunchedEffect
        delay(waitMs)
        if (!resolving) {
            startLinkRefresh("Refreshing stream link…", blocking = false)
        }
    }

    // A stream that never starts should say so and offer Retry instead of
    // spinning forever with no way out.
    LaunchedEffect(buffering, error, channel.id, resolving) {
        slow = false
        if (buffering && error == null && !resolving) {
            delay(12_000)
            if (buffering && error == null && !resolving) slow = true
        }
    }

    // Controls fade away after a few seconds of playback; any press restarts
    // the countdown (controlsTick).
    LaunchedEffect(controlsVisible, playing, buffering, controlsTick) {
        if (controlsVisible && playing && !buffering) {
            delay(4_000)
            controlsVisible = false
        }
    }

    // Leaving the app pauses playback (there is no background-play service),
    // except when the video is in picture-in-picture, where it must keep going.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && activity?.inPip != true) player.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler {
        player.stop()
        onClose()
    }

    Box(modifier = modifier.background(Color.Black)) {
        AndroidView(factory = { playerView }, modifier = Modifier.fillMaxSize())

        // Off-screen WebView that re-opens the channel's source page to obtain
        // a fresh signed stream link. It is only composed while resolving.
        if (resolving) {
            val target = channel
            HiddenStreamResolver(
                pageUrl = target.pageUrl,
                targetUrl = target.url,
                targetType = target.type,
                generation = resolveGeneration,
                timeoutMs = LINK_REFRESH_TIMEOUT_MS,
                onResolved = { fresh ->
                    if (latestChannel.id == target.id) {
                        resolving = false
                        refreshBlocking = false
                        statusNote = null
                        error = null
                        buffering = true
                        slow = false
                        // Updates the library in place (same channel id); the
                        // new URL recomposes this screen and reloads ExoPlayer.
                        onRefreshUrl(target.id, fresh)
                    }
                },
                onFailed = {
                    if (latestChannel.id == target.id) {
                        resolving = false
                        statusNote = null
                        if (refreshBlocking) {
                            refreshBlocking = false
                            try {
                                player.stop()
                            } catch (_: Throwable) {
                            }
                            buffering = false
                            error = if (StreamUrlExpiry.isExpired(target.url, System.currentTimeMillis())) {
                                "This stream's temporary link expired and its page didn't provide a fresh one. Tap Retry in a moment."
                            } else {
                                "Couldn't fetch a fresh stream link from the channel's page. Tap Retry to try again."
                            }
                        }
                    }
                },
                modifier = Modifier.size(1.dp)
            )
        }

        // Tap anywhere toggles the controls; it sits below them in the stack.
        if (!inPip) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { controlsVisible = !controlsVisible }
            )
        }

        error?.let { message ->
            Column(
                modifier = Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(message, style = MaterialTheme.typography.bodyLarge, color = Color.White)
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { retryPlayback() }) { Text("Retry") }
                    Button(onClick = {
                        player.stop()
                        onClose()
                    }) { Text("Back to library") }
                }
            }
        }

        if (buffering && error == null && !inPip) {
            Column(
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = Color.White)
                Spacer(Modifier.height(12.dp))
                Text(
                    statusNote ?: if (slow) "Still loading…" else "Loading…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
                if (slow && !resolving) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "The stream is slow or blocked. Check the connection or retry.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.LightGray
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { retryPlayback() }) { Text("Retry") }
                }
            }
        }

        if (!inPip && controlsVisible) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(16.dp)
            ) {
                Text(
                    displayTitle(channel),
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White
                )
                Text(
                    channel.category,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.LightGray
                )
            }

            // Two rows: Prev / Play-Pause / Next as equal thirds, then
            // PiP / Full-Half at two thirds of the width.
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = if (expanded) 120.dp else 12.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = { controlsTick++; onPrev() },
                        modifier = Modifier.weight(1f).height(52.dp),
                        shape = RoundedCornerShape(50)
                    ) { PlayerIcon(PlayerIconKind.Prev, "Previous channel") }
                    Button(
                        onClick = {
                            controlsTick++
                            if (playing) player.pause() else player.play()
                        },
                        modifier = Modifier.weight(1f).height(52.dp),
                        shape = RoundedCornerShape(50)
                    ) {
                        if (playing) {
                            PlayerIcon(PlayerIconKind.Pause, "Pause")
                        } else {
                            PlayerIcon(PlayerIconKind.Play, "Play")
                        }
                    }
                    FilledTonalButton(
                        onClick = { controlsTick++; onNext() },
                        modifier = Modifier.weight(1f).height(52.dp),
                        shape = RoundedCornerShape(50)
                    ) { PlayerIcon(PlayerIconKind.Next, "Next channel") }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (activity != null && activity.pipSupported) {
                        FilledTonalButton(
                            onClick = { controlsTick++; activity.enterPip() },
                            modifier = Modifier.weight(1f).height(44.dp),
                            shape = RoundedCornerShape(50)
                        ) { PlayerIcon(PlayerIconKind.Pip, "Picture in picture") }
                    }
                    FilledTonalButton(
                        onClick = { lockEnabled = !lockEnabled },
                        modifier = Modifier.weight(1f).height(44.dp),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(if (lockEnabled) "\uD83D\uDD12" else "\uD83D\uDD13")
                    }
                    FilledTonalButton(
                        onClick = { controlsTick++; onToggleExpanded() },
                        modifier = Modifier.weight(1f).height(44.dp),
                        shape = RoundedCornerShape(50)
                    ) {
                        if (expanded) {
                            PlayerIcon(PlayerIconKind.Half, "Half screen")
                        } else {
                            PlayerIcon(PlayerIconKind.Full, "Full screen")
                        }
                    }
                }
            }
        }
    }
}

/** HTTP status behind an ExoPlayer error, or 0 when the error has none. */
private fun httpStatusOf(e: PlaybackException): Int {
    var cause: Throwable? = e
    var depth = 0
    while (cause != null && depth < 8) {
        if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
        cause = cause.cause
        depth++
    }
    return 0
}

/** Network hiccups and server-side 5xx responses are worth a quiet retry. */
private fun isTransientPlaybackError(e: PlaybackException): Boolean = when (e.errorCode) {
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_TIMEOUT,
    PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> true
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
        val status = httpStatusOf(e)
        status >= 500 || status == 0
    }
    else -> false
}

private fun friendlyPlaybackError(e: PlaybackException): String = when (e.errorCode) {
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
        "Could not reach the stream. Check the connection and try again."
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
        "The stream server refused the request (HTTP error)."
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED ->
        "This device cannot decode this stream's audio/video format."
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ->
        "The stream's playlist is malformed."
    else -> "Playback failed: " + (e.message ?: e.errorCodeName)
}

enum class PlayerIconKind { Play, Pause, Prev, Next, Pip, Full, Half }

/**
 * Hand-drawn control icons: Android's default font has no reliable glyphs
 * for pause/skip/fullscreen, so these are vector shapes instead.
 */
@Composable
private fun PlayerIcon(
    kind: PlayerIconKind,
    label: String,
    tint: Color = LocalContentColor.current
) {
    Canvas(
        modifier = Modifier
            .size(24.dp)
            .semantics { contentDescription = label }
    ) {
        val w = size.width
        val h = size.height
        when (kind) {
            PlayerIconKind.Play -> {
                val path = Path().apply {
                    moveTo(w * 0.22f, h * 0.12f)
                    lineTo(w * 0.86f, h * 0.5f)
                    lineTo(w * 0.22f, h * 0.88f)
                    close()
                }
                drawPath(path, tint)
            }
            PlayerIconKind.Pause -> {
                val bar = w * 0.18f
                val radius = CornerRadius(bar * 0.35f)
                drawRoundRect(tint, Offset(w * 0.24f, h * 0.14f), Size(bar, h * 0.72f), radius)
                drawRoundRect(tint, Offset(w * 0.58f, h * 0.14f), Size(bar, h * 0.72f), radius)
            }
            PlayerIconKind.Prev -> {
                drawRoundRect(
                    tint, Offset(w * 0.14f, h * 0.15f), Size(w * 0.1f, h * 0.7f),
                    CornerRadius(w * 0.04f)
                )
                val path = Path().apply {
                    moveTo(w * 0.84f, h * 0.15f)
                    lineTo(w * 0.84f, h * 0.85f)
                    lineTo(w * 0.32f, h * 0.5f)
                    close()
                }
                drawPath(path, tint)
            }
            PlayerIconKind.Next -> {
                val path = Path().apply {
                    moveTo(w * 0.16f, h * 0.15f)
                    lineTo(w * 0.16f, h * 0.85f)
                    lineTo(w * 0.68f, h * 0.5f)
                    close()
                }
                drawPath(path, tint)
                drawRoundRect(
                    tint, Offset(w * 0.76f, h * 0.15f), Size(w * 0.1f, h * 0.7f),
                    CornerRadius(w * 0.04f)
                )
            }
            PlayerIconKind.Pip -> {
                val stroke = w * 0.07f
                drawRoundRect(
                    tint, Offset(w * 0.12f, h * 0.2f), Size(w * 0.76f, h * 0.6f),
                    CornerRadius(w * 0.1f), style = Stroke(stroke)
                )
                drawRoundRect(
                    tint, Offset(w * 0.5f, h * 0.5f), Size(w * 0.3f, h * 0.22f),
                    CornerRadius(w * 0.04f)
                )
            }
            PlayerIconKind.Full -> {
                val stroke = w * 0.08f
                val cap = StrokeCap.Round
                // four corners pointing outward
                drawLine(tint, Offset(w * 0.14f, h * 0.34f), Offset(w * 0.14f, h * 0.14f), stroke, cap)
                drawLine(tint, Offset(w * 0.14f, h * 0.14f), Offset(w * 0.34f, h * 0.14f), stroke, cap)
                drawLine(tint, Offset(w * 0.66f, h * 0.14f), Offset(w * 0.86f, h * 0.14f), stroke, cap)
                drawLine(tint, Offset(w * 0.86f, h * 0.14f), Offset(w * 0.86f, h * 0.34f), stroke, cap)
                drawLine(tint, Offset(w * 0.14f, h * 0.66f), Offset(w * 0.14f, h * 0.86f), stroke, cap)
                drawLine(tint, Offset(w * 0.14f, h * 0.86f), Offset(w * 0.34f, h * 0.86f), stroke, cap)
                drawLine(tint, Offset(w * 0.66f, h * 0.86f), Offset(w * 0.86f, h * 0.86f), stroke, cap)
                drawLine(tint, Offset(w * 0.86f, h * 0.86f), Offset(w * 0.86f, h * 0.66f), stroke, cap)
            }
            PlayerIconKind.Half -> {
                val stroke = w * 0.07f
                drawRoundRect(
                    tint, Offset(w * 0.14f, h * 0.18f), Size(w * 0.72f, h * 0.64f),
                    CornerRadius(w * 0.08f), style = Stroke(stroke)
                )
                // the top half filled: "half screen"
                drawRect(
                    tint,
                    Offset(w * 0.14f + stroke, h * 0.18f + stroke),
                    Size(w * 0.72f - stroke * 2, h * 0.32f - stroke)
                )
            }
        }
    }
}
