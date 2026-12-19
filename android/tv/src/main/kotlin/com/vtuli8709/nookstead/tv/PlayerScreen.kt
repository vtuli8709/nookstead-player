package com.vtuli8709.nookstead.tv

import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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

/**
 * Plays one channel. The player is created once and survives channel changes
 * and the small/full-screen toggle.
 *
 * - expanded: full screen and owns the remote (OK = small window,
 *   Up/Down = previous/next channel, Back = stop).
 * - small: just the video surface; the library behind keeps the focus.
 */
@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    channel: Channel,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onNext: () -> Unit,
    onPrev: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    var buffering by remember { mutableStateOf(true) }

    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            playWhenReady = true
        }
    }
    val playerView = remember {
        PlayerView(context).apply {
            useController = false
            // SurfaceView inside Compose can stay black until a relayout;
            // Media3 ships a workaround for exactly that.
            setEnableComposeSurfaceSyncWorkaround(true)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
    }

    DisposableEffect(Unit) {
        playerView.player = player
        player.addListener(object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                error = friendlyPlaybackError(e)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                buffering = playbackState == Player.STATE_BUFFERING
            }
        })
        onDispose {
            playerView.player = null
            player.release()
        }
    }

    LaunchedEffect(channel.id, channel.url) {
        error = null
        val headers = buildMap {
            if (channel.referer.isNotEmpty()) put("Referer", channel.referer)
            if (channel.origin.isNotEmpty()) put("Origin", channel.origin)
        }
        val dataSource = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("Nookstead-Player-TV/$APP_VERSION")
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

    if (expanded) {
        BackHandler {
            player.stop()
            onClose()
        }
    }

    Box(modifier.background(Color.Black)) {
        AndroidView(factory = { playerView }, modifier = Modifier.fillMaxSize())

        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(20.dp)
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

        error?.let { message ->
            Column(
                modifier = Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(message, style = MaterialTheme.typography.bodyLarge, color = Color.White)
                Spacer(Modifier.height(12.dp))
                Button(onClick = {
                    player.stop()
                    onClose()
                }) { Text("Back to library") }
            }
        }

        if (buffering && error == null) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                CircularProgressIndicator(color = Color.White)
                Spacer(Modifier.height(12.dp))
                Text("Loading…", style = MaterialTheme.typography.bodyMedium, color = Color.White)
            }
        }

        if (expanded) {
            val focusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) { focusRequester.requestFocus() }
            Box(
                Modifier
                    .fillMaxSize()
                    .focusRequester(focusRequester)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.DirectionDown -> { onNext(); true }
                            Key.DirectionUp -> { onPrev(); true }
                            Key.DirectionCenter, Key.Enter -> { onToggleExpanded(); true }
                            else -> false
                        }
                    }
            )
            Text(
                "OK: small window · Up/Down: channel · Back: stop",
                style = MaterialTheme.typography.bodySmall,
                color = Color.LightGray,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(20.dp)
            )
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
