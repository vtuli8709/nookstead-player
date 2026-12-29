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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.vtuli8709.nookstead.core.model.Channel
import kotlinx.coroutines.delay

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

    fun retryPlayback() {
        // Clear the previous error state too; otherwise the error screen stays
        // on top of a retried stream that is actually loading again.
        error = null
        buffering = true
        slow = false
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
                buffering = false
                error = friendlyPlaybackError(e)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_READY) {
                    error = null
                    slow = false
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

    // Player loads once when composable is attached; retry is handled via the Retry button below.
    LaunchedEffect(channel.id, channel.url) {
        error = null
        buffering = true
        slow = false
        // After ON_PAUSE paused playback, switching channels must resume; the
        // old source's playWhenReady=false lingered and left the new one frozen.
        player.playWhenReady = true
        android.util.Log.i("NooksteadPlayer", "loading " + channel.id + " " + displayTitle(channel))
        val headers = buildMap {
            if (channel.referer.isNotEmpty()) put("Referer", channel.referer)
            if (channel.origin.isNotEmpty()) put("Origin", channel.origin)
        }
        val dataSource = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("Nookstead-Player-Mobile/$APP_VERSION")
            .apply { if (headers.isNotEmpty()) setDefaultRequestProperties(headers) }

        val item = MediaItem.fromUri(channel.url)
        val source = when (channel.type.uppercase()) {
            "HLS" -> HlsMediaSource.Factory(dataSource).createMediaSource(item)
            "DASH" -> DashMediaSource.Factory(dataSource).createMediaSource(item)
            else -> ProgressiveMediaSource.Factory(dataSource).createMediaSource(item)
        }
        player.setMediaSource(source)
        player.prepare()
    }

    // A stream that never starts should say so and offer Retry instead of
    // spinning forever with no way out.
    LaunchedEffect(buffering, error, channel.id) {
        slow = false
        if (buffering && error == null) {
            delay(12_000)
            if (buffering && error == null) slow = true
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
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = Color.White)
                Spacer(Modifier.height(12.dp))
                Text(
                    if (slow) "Still loading…" else "Loading…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White
                )
                if (slow) {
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
