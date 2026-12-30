package com.vtuli8709.nookstead.mobile

import android.Manifest
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.expiry.ChannelExpiry
import com.vtuli8709.nookstead.core.health.StreamHealthChecker
import com.vtuli8709.nookstead.core.health.StreamUrlExpiry
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.sync.JoinPayload
import com.vtuli8709.nookstead.core.sync.JoinQr
import com.vtuli8709.nookstead.core.sync.PairQr
import com.vtuli8709.nookstead.core.sync.PairQrPayload
import com.vtuli8709.nookstead.core.sync.SyncException
import com.vtuli8709.nookstead.mobile.browser.BrowserScreen
import com.vtuli8709.nookstead.mobile.browser.StreamDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

private const val PUBLIC_UPDATE_FEED = "https://github.com/vtuli8709/nookstead-player/releases/latest/download"

/** Soft light color scheme for the whole app UI. */
private val NooksteadColorScheme = lightColorScheme(
    primary = Color(0xFF5B6FD6),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDDE3FF),
    onPrimaryContainer = Color(0xFF1A2552),
    secondary = Color(0xFF4F8A8B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD7F0F0),
    onSecondaryContainer = Color(0xFF163536),
    tertiary = Color(0xFFB06A7A),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFBE1E6),
    onTertiaryContainer = Color(0xFF3E1D25),
    background = Color(0xFFF7F8FC),
    onBackground = Color(0xFF1C2230),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1C2230),
    surfaceVariant = Color(0xFFEEF1F7),
    onSurfaceVariant = Color(0xFF556070),
    outline = Color(0xFFD4DAE6)
)

enum class Screen { Pair, Library, Settings, Browser }

private data class SharedPlayLink(
    val url: String,
    val title: String = "",
    val referer: String = "",
    val origin: String = "",
    val type: String = ""
)

private fun parsePlayLink(text: String): SharedPlayLink? {
    return try {
        val uri = android.net.Uri.parse(text)
        if (uri.scheme != "nookstead" || uri.host != "play") return null
        val url = uri.getQueryParameter("url").orEmpty().trim()
        if (!(url.startsWith("http://") || url.startsWith("https://"))) return null
        SharedPlayLink(
            url = url,
            title = uri.getQueryParameter("title").orEmpty(),
            referer = uri.getQueryParameter("referer").orEmpty(),
            origin = uri.getQueryParameter("origin").orEmpty(),
            type = uri.getQueryParameter("type").orEmpty()
        )
    } catch (_: Throwable) {
        null
    }
}

@Composable
fun NooksteadApp(incoming: IncomingLink? = null) {
    val context = LocalContext.current
    val state = remember { NooksteadState.get(context) }
    val scope = rememberCoroutineScope()
    var screen by remember { mutableStateOf(if (state.pairing == null) Screen.Pair else Screen.Library) }
    var prefill by remember { mutableStateOf<PairQrPayload?>(null) }
    var pendingPlayId by remember { mutableStateOf<String?>(null) }
    var browserUrl by remember { mutableStateOf<String?>(null) }
    var pendingJoin by remember { mutableStateOf<JoinPayload?>(null) }
    var joinBusy by remember { mutableStateOf(false) }

    // A nookstead:// link from a QR scan or browser: join an existing
    // connection, or prefill the pair screen with the desktop's address/code.
    // An http(s) link (shared from another app) is saved and played.
    LaunchedEffect(incoming) {
        val text = incoming?.text ?: return@LaunchedEffect
        val join = JoinQr.decode(text)
        if (join != null) {
            // Never replace an existing pairing silently: ask first.
            pendingJoin = join
        } else {
            val pair = PairQr.decode(text)
            if (pair != null) {
                prefill = pair
                screen = Screen.Pair
            } else {
                val play = parsePlayLink(text)
                if (play != null) {
                    try {
                        val channel = state.upsertSharedChannel(
                            url = play.url,
                            title = play.title,
                            referer = play.referer,
                            origin = play.origin,
                            type = play.type
                        )
                        pendingPlayId = channel.id
                        screen = Screen.Library
                    } catch (_: Throwable) {
                    }
                } else if (text.startsWith("http://") || text.startsWith("https://") || text.contains("http://") || text.contains("https://")) {
                    val shared = StreamDetector.extractShareUrl(text)
                    if (shared != null && StreamDetector.looksLikeDirectMedia(shared)) {
                        // A direct stream link: save it and start playing right away.
                        try {
                            val channel = state.upsertSharedUrl(text)
                            pendingPlayId = channel.id
                            screen = Screen.Library
                        } catch (_: Throwable) {
                        }
                    } else if (shared != null) {
                        // A shared web page: open it in the built-in browser to find its streams.
                        browserUrl = shared
                        screen = Screen.Browser
                    }
                }
            }
        }
    }

    // Restart the browser bridge after an app relaunch if it was left on.
    LaunchedEffect(Unit) {
        if (BridgePrefs.isOn(context)) BridgeService.start(context)
    }

    MaterialTheme(colorScheme = NooksteadColorScheme) {
        // Black behind the display cutout (camera notch) so the cutout area is
        // always black, especially in landscape / full-screen player mode.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            // The window draws edge to edge behind the status bar and camera
            // cutout; keep all UI below the cutout (and clear of it in landscape)
            // so nothing sits under the front camera.
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout),
                color = MaterialTheme.colorScheme.background
            ) {
                AnimatedContent(
                    targetState = screen,
                    transitionSpec = {
                        (fadeIn(animationSpec = androidx.compose.animation.core.tween(220)) +
                            slideInHorizontally(animationSpec = androidx.compose.animation.core.tween(220)) { it / 8 }) togetherWith
                            (fadeOut(animationSpec = androidx.compose.animation.core.tween(180)) +
                                slideOutHorizontally(animationSpec = androidx.compose.animation.core.tween(180)) { -it / 8 })
                    },
                    label = "screen"
                ) { target ->
                    when (target) {
                        Screen.Pair -> PairScreen(
                            state = state,
                            initial = prefill,
                            onPaired = {
                                prefill = null
                                screen = Screen.Library
                            },
                            onOpenBrowser = {
                                prefill = null
                                screen = Screen.Browser
                            }
                        )
                        Screen.Library -> LibraryScreen(
                            state,
                            pendingPlayId = pendingPlayId,
                            onPlayedIncoming = { pendingPlayId = null },
                            onSettings = { screen = Screen.Settings },
                            onOpenBrowser = { screen = Screen.Browser }
                        )
                        Screen.Settings -> SettingsScreen(state, onBack = { screen = Screen.Library }) { screen = Screen.Pair }
                        Screen.Browser -> BrowserScreen(
                            state = state,
                            initialUrl = browserUrl,
                            onBack = { screen = Screen.Library },
                            onPlay = { id ->
                                pendingPlayId = id
                                screen = Screen.Library
                            },
                            onUrlChange = { url -> browserUrl = url }
                        )
                    }
                }
            }
        }
    }

    pendingJoin?.let { join ->
        AlertDialog(
            onDismissRequest = { if (!joinBusy) pendingJoin = null },
            title = { Text("Join this connection?") },
            text = {
                Text(
                    "Connect to \"${join.desktopName.ifBlank { join.baseUrl }}\" and sync its library? " +
                        "This replaces the current desktop pairing on this device. " +
                        "Channels already saved on this device are kept and merged."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !joinBusy,
                    onClick = {
                        joinBusy = true
                        scope.launch {
                            try {
                                state.joinConnection(join)
                            } catch (_: Throwable) {
                                // The pairing is saved anyway; the library screen can retry.
                            } finally {
                                joinBusy = false
                                pendingJoin = null
                            }
                            screen = Screen.Library
                        }
                    }
                ) { Text(if (joinBusy) "Joining…" else "Join") }
            },
            dismissButton = {
                TextButton(enabled = !joinBusy, onClick = { pendingJoin = null }) { Text("Cancel") }
            }
        )
    }
}

/* ---------- Pair screen ---------- */

@Composable
private fun PairScreen(
    state: NooksteadAppState,
    initial: PairQrPayload?,
    onPaired: () -> Unit,
    onOpenBrowser: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    var host by remember(initial) { mutableStateOf(initial?.hostInput ?: state.lastHost) }
    var code by remember(initial) { mutableStateOf(initial?.code ?: "") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingJoin by remember { mutableStateOf<JoinPayload?>(null) }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents != null) {
            val join = JoinQr.decode(contents)
            if (join != null) {
                // Ask before replacing the pairing; the code carries a bearer token.
                pendingJoin = join
            } else {
                val payload = PairQr.decode(contents)
                if (payload == null) {
                    error = "That QR code is not a Nookstead pairing code."
                } else {
                    host = payload.hostInput
                    code = payload.code
                    error = null
                }
            }
        }
    }

    fun connect() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                state.pair(host, code)
                onPaired()
            } catch (e: SyncException) {
                error = when {
                    e.status == 401 && e.attemptsLeft != null ->
                        "Wrong code. ${e.attemptsLeft} attempt(s) left."
                    e.status == 403 -> "The pairing window closed. Show a new code on the desktop."
                    else -> e.message
                }
            } catch (e: IllegalArgumentException) {
                error = e.message
            } catch (e: IOException) {
                error = "Could not reach $host. Check the address and that Sync is open on the desktop."
            } catch (e: Throwable) {
                error = e.message ?: "Something went wrong"
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
    ) {
        Text("Nookstead Player", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text("Connect to the desktop that runs Nookstead Player", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {
                scanLauncher.launch(
                    ScanOptions().apply {
                        setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        setPrompt("Scan the pairing QR shown in Nookstead Player on the desktop or TV")
                        setBeepEnabled(false)
                        setOrientationLocked(false)
                    }
                )
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Scan QR from the desktop")
        }
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = host,
            onValueChange = { host = it },
            label = { Text("Desktop address") },
            placeholder = { Text("192.168.1.20") },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = code,
            onValueChange = { code = it.filter(Char::isDigit).take(6) },
            label = { Text("Pairing code") },
            placeholder = { Text("000000") },
            singleLine = true,
            enabled = !busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        Text(
            "On the desktop: open Sync, then Show pairing code. The code expires after two minutes.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        error?.let { err ->
            Spacer(Modifier.height(16.dp))
            Text(err, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = ::connect,
            enabled = !busy && code.length == 6 && host.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (busy) "Connecting…" else "Connect")
        }
        if (state.lastHost.isNotEmpty() && host != state.lastHost) {
            Spacer(Modifier.height(12.dp))
            Button(onClick = { host = state.lastHost }, enabled = !busy) {
                Text("Use last address (${state.lastHost})")
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("Connecting as ${state.deviceName}", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onOpenBrowser, enabled = !busy) {
            Text("Use the browser without pairing")
        }
    }

    pendingJoin?.let { join ->
        AlertDialog(
            onDismissRequest = { if (!busy) pendingJoin = null },
            title = { Text("Join this connection?") },
            text = {
                Text(
                    "Connect to \"${join.desktopName.ifBlank { join.baseUrl }}\" and sync its library? " +
                        "This replaces the current desktop pairing on this device. " +
                        "Channels already saved on this device are kept and merged."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                state.joinConnection(join)
                                pendingJoin = null
                                onPaired()
                            } catch (e: Throwable) {
                                error = e.message ?: "Could not use that code"
                            } finally {
                                busy = false
                            }
                        }
                    }
                ) { Text(if (busy) "Joining…" else "Join") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { pendingJoin = null }) { Text("Cancel") }
            }
        )
    }
}

/* ---------- Library screen ---------- */

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryScreen(state: NooksteadAppState, pendingPlayId: String? = null, onPlayedIncoming: () -> Unit = {}, onSettings: () -> Unit, onOpenBrowser: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var playingId by remember { mutableStateOf<String?>(null) }
    // Resolved from the library each recomposition so renames and health
    // updates from a sync show up in the player without reopening it.
    val playing = playingId?.let { id -> state.library.channels.firstOrNull { it.id == id } }
    var playerExpanded by remember { mutableStateOf(true) }
    var pasteLink by remember { mutableStateOf("") }

    LaunchedEffect(pendingPlayId) {
        val id = pendingPlayId ?: return@LaunchedEffect
        // Stop any currently playing player BEFORE loading new one to prevent UI freeze
        // This ensures the old player is fully released before the new one is created
        playingId = id
        playerExpanded = true
        onPlayedIncoming()
    }
    var liveOnly by remember { mutableStateOf(true) }
    var checking by remember { mutableStateOf(false) }
    var checkProgress by remember { mutableStateOf("") }
    var confirmDeleteStates by remember { mutableStateOf<Set<String>?>(null) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmDeleteSelected by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val allAlive = state.library.channels.filter { it.deletedAt == null }
    val channels = if (liveOnly) {
        // "Live only" hides channels known to be dead, but never hides
        // channels that simply have not been checked yet (e.g. just saved).
        allAlive.filter { channel ->
            val health = channel.health
            health == null || health.checkedAt.isBlank() ||
                health.state == StreamHealthChecker.STATE_LIVE ||
                health.state == "unknown"
        }
    } else {
        allAlive
    }

    fun switchChannel(delta: Int) {
        val list = channels.ifEmpty { allAlive }
        if (list.isEmpty()) return
        val index = list.indexOfFirst { it.id == playingId }
        val next = if (index < 0) list.first() else list[(index + delta + list.size) % list.size]
        playingId = next.id
    }

    fun play(channel: Channel) {
        playingId = channel.id
    }

    suspend fun sync() {
        busy = true
        error = null
        message = null
        try {
            val stats = state.syncNow()
            message = if (stats != null) {
                "Sync complete: ${stats.added} added, ${stats.updated} updated"
            } else {
                "Sync complete"
            }
        } catch (e: SyncException) {
            error = when {
                e.status == 401 -> "This device was unpaired on the desktop. Pair again."
                else -> e.message
            }
        } catch (e: IOException) {
            error = "Could not reach the desktop. Make sure Nookstead Player is running on it and both are on the same Wi-Fi."
        } catch (e: Throwable) {
            error = e.message ?: "Sync failed"
        } finally {
            busy = false
        }
    }

    val expiredCount = allAlive.count { ChannelExpiry.isExpired(it) }
    val restrictedCount = allAlive.count { ChannelExpiry.isRestricted(it) }

    fun checkLive(targets: List<Channel>) {
        if (checking || targets.isEmpty()) return
        checking = true
        checkProgress = "0/${targets.size}"
        scope.launch {
            try {
                val live = state.refreshHealth(targets) { done, total ->
                    checkProgress = "$done/$total"
                }
                message = "Live check: $live of ${targets.size} reachable"
            } catch (e: Throwable) {
                error = e.message ?: "Live check failed"
            } finally {
                checking = false
                checkProgress = ""
            }
        }
    }

    fun toggleSelected(id: String) {
        selectedIds = if (selectedIds.contains(id)) selectedIds - id else selectedIds + id
    }

    fun exitSelectionMode() {
        selectionMode = false
        selectedIds = emptySet()
        confirmDeleteSelected = false
    }

    fun deleteSelected() {
        val ids = selectedIds.toList()
        if (ids.isEmpty()) return
        scope.launch {
            try {
                val playingWasDeleted = playingId != null && ids.contains(playingId)
                state.deleteChannels(ids)
                if (playingWasDeleted) {
                    playingId = null
                    playerExpanded = true
                }
                message = "${ids.size} channel(s) deleted"
                exitSelectionMode()
            } catch (e: Throwable) {
                error = e.message ?: "Delete failed"
            }
        }
    }

    // Background upkeep: check anything never checked or older than 15
    // minutes, repeat while the library is visible and nothing is playing.
    // Heavy background checks during playback caused jank/freezes, so they
    // are paused while a player is open. Channels are only hidden when dead;
    // they are never auto-deleted (that stays an explicit user action).
    LaunchedEffect(playingId) {
        if (playingId != null) return@LaunchedEffect
        delay(3_000)
        while (true) {
            if (!checking) {
                val current = state.library.channels.filter { it.deletedAt == null }
                val stale = current.filter {
                    val checked = it.health?.checkedAt
                    checked.isNullOrEmpty() ||
                        (Schema.parseMillis(checked) ?: 0L) < System.currentTimeMillis() - 15 * 60_000L
                }.take(40)
                if (stale.isNotEmpty()) {
                    checking = true
                    checkProgress = "0/${stale.size}"
                    try {
                        val live = state.refreshHealth(stale) { done, total ->
                            checkProgress = "$done/$total"
                        }
                        message = "Live check: $live of ${stale.size} reachable"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        error = e.message ?: "Live check failed"
                    } finally {
                        checking = false
                        checkProgress = ""
                    }
                }
            }
            delay(15 * 60_000L)
        }
    }

    Box(Modifier.fillMaxSize()) {
    if (playing == null || !playerExpanded) {
    Column(
        modifier = if (playing != null) {
            Modifier.fillMaxWidth().fillMaxHeight(0.5f).align(Alignment.BottomCenter).padding(20.dp)
        } else {
            Modifier.fillMaxSize().padding(20.dp)
        }
    ) {
        Column {
            Text("Nookstead Player", style = MaterialTheme.typography.headlineSmall)
            Text(
                "${channels.size} channels · ${state.pairing?.desktopName ?: "?"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (playing == null) {
        Spacer(Modifier.height(12.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (selectionMode) {
                Button(onClick = { selectedIds = channels.map { it.id }.toSet() }) {
                    Text("Select all")
                }
                Button(onClick = { selectedIds = emptySet() }) {
                    Text("Select none")
                }
                Button(
                    onClick = { if (selectedIds.isNotEmpty()) confirmDeleteSelected = true },
                    enabled = selectedIds.isNotEmpty()
                ) {
                    Text("Delete (${selectedIds.size})")
                }
                Button(onClick = { exitSelectionMode() }) {
                    Text("Cancel")
                }
            } else {
                Button(onClick = onOpenBrowser) {
                    Text("Browser")
                }
                Button(onClick = { scope.launch { sync() } }, enabled = !busy) {
                    Text(if (busy) "Syncing…" else "Sync now")
                }
                Button(onClick = { checkLive(allAlive) }, enabled = !checking && allAlive.isNotEmpty()) {
                    Text(if (checking) "Checking $checkProgress…" else "Check live")
                }
                Button(onClick = { liveOnly = !liveOnly }) {
                    Text(if (liveOnly) "Live only: ON" else "Live only: OFF")
                }
                if (expiredCount > 0) {
                    Button(onClick = { confirmDeleteStates = ChannelExpiry.DELETABLE_EXPIRED }) {
                        Text("Delete expired ($expiredCount)")
                    }
                }
                if (restrictedCount > 0) {
                    Button(onClick = { confirmDeleteStates = ChannelExpiry.DELETABLE_RESTRICTED }) {
                        Text("Delete restricted ($restrictedCount)")
                    }
                }
                Button(onClick = {
                    selectionMode = true
                    selectedIds = emptySet()
                }) {
                    Text("Select")
                }
                Button(onClick = onSettings) { Text("Settings") }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            if (state.lastSyncedAt.isBlank()) "Not synced yet"
            else "Last sync " + prettyTime(state.lastSyncedAt),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        }
        error?.let { err ->
            Spacer(Modifier.height(8.dp))
            Text(err, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        message?.let { msg ->
            Spacer(Modifier.height(8.dp))
            Text(msg, style = MaterialTheme.typography.bodyMedium)
        }
        state.notice?.let { note ->
            Spacer(Modifier.height(8.dp))
            Text(
                note,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.clickable { state.clearNotice() }
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = pasteLink,
                onValueChange = { pasteLink = it },
                label = { Text("Paste stream link") },
                placeholder = { Text("https://...m3u8") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val text = pasteLink
                    scope.launch {
                        try {
                            val channel = state.upsertSharedUrl(text)
                            pasteLink = ""
                            playingId = channel.id
                            playerExpanded = true
                            message = "Playing link"
                        } catch (e: Throwable) {
                            error = e.message ?: "Could not play that link"
                        }
                    }
                },
                enabled = pasteLink.isNotBlank()
            ) { Text("Play") }
        }
        Spacer(Modifier.height(12.dp))
        if (channels.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (liveOnly && allAlive.isNotEmpty()) {
                            "No live channels. Run Check live or turn Live only off."
                        } else {
                            "No channels yet. Open the Browser to find a stream, or pair with the desktop to pull its library."
                        }
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = onOpenBrowser) { Text("Open Browser") }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(channels, key = { it.id }) { channel ->
                    ChannelRow(
                        channel = channel,
                        selectionMode = selectionMode,
                        selected = selectedIds.contains(channel.id),
                        active = playingId == channel.id,
                        onPlay = { playingId = channel.id },
                        onDetails = { selectedId = channel.id },
                        onToggleSelect = { toggleSelected(channel.id) }
                    )
                }
            }
        }
    }
    }

    playing?.let { channel ->
        PlayerScreen(
            channel = channel,
            expanded = playerExpanded,
            onToggleExpanded = { playerExpanded = !playerExpanded },
            onClose = { playingId = null },
            onNext = { switchChannel(1) },
            onPrev = { switchChannel(-1) },
            onRefreshUrl = { id, url ->
                scope.launch { state.refreshChannelLink(id, url) }
            },
            modifier = if (playerExpanded) {
                Modifier.fillMaxSize()
            } else {
                Modifier.fillMaxWidth().fillMaxHeight(0.5f).align(Alignment.TopCenter)
            }
        )
    }
    }

    selectedId?.let { id ->
        state.library.channels.firstOrNull { it.id == id }?.let { channel ->
            ChannelDetailDialog(
                channel = channel,
                onPlay = {
                    if (ChannelExpiry.isExpired(channel)) {
                        error = "This channel is expired. Turn Live only off to see it, or delete it."
                    } else {
                        selectedId = null
                        playingId = channel.id
                    }
                },
                onClose = { selectedId = null },
                onRename = { title ->
                    scope.launch { state.renameChannel(channel.id, title) }
                },
                onCategory = { category ->
                    scope.launch { state.setChannelCategory(channel.id, category) }
                },
                onDelete = {
                    selectedId = null
                    scope.launch { state.deleteChannel(channel.id) }
                }
            )
        }
    }

    if (confirmDeleteSelected) {
        val count = selectedIds.size
        Dialog(onDismissRequest = { confirmDeleteSelected = false }) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        "Delete selected channels?",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text(
                        "$count channel(s) will be removed. After the next sync this stays deleted on every device.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { deleteSelected() }) { Text("Delete") }
                        Button(onClick = { confirmDeleteSelected = false }) { Text("Cancel") }
                    }
                }
            }
        }
    }

    confirmDeleteStates?.let { states ->
        val restricted = states == ChannelExpiry.DELETABLE_RESTRICTED
        val count = if (restricted) restrictedCount else expiredCount
        Dialog(onDismissRequest = { confirmDeleteStates = null }) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        if (restricted) "Delete restricted channels?" else "Delete expired channels?",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text(
                        "$count channel(s) will be removed on every device after the next sync. This cannot be undone.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = {
                            confirmDeleteStates = null
                            scope.launch {
                                val removed = state.deleteByStates(states)
                                message = "$removed channel(s) deleted"
                            }
                        }) { Text("Delete") }
                        Button(onClick = { confirmDeleteStates = null }) { Text("Cancel") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelRow(
    channel: Channel,
    selectionMode: Boolean,
    selected: Boolean,
    active: Boolean,
    onPlay: (Channel) -> Unit,
    onDetails: (Channel) -> Unit,
    onToggleSelect: (Channel) -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { if (selectionMode) onToggleSelect(channel) else onPlay(channel) },
                onLongClick = { if (selectionMode) onToggleSelect(channel) else onDetails(channel) }
            ),
        shape = RoundedCornerShape(10.dp),
        color = when {
            selected || active -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceVariant
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectionMode) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = { onToggleSelect(channel) }
                )
                Spacer(Modifier.width(8.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(displayTitle(channel), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(
                    "${channel.category} · ${channel.type.ifEmpty { "STREAM" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                val health = channel.health
                when {
                    StreamUrlExpiry.isExpired(channel.url, System.currentTimeMillis()) -> Text(
                        "⟳ LINK EXPIRED",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFFB300)
                    )
                    health?.state == StreamHealthChecker.STATE_LIVE -> Text(
                        "● LIVE",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF4CAF50)
                    )
                    health?.state == StreamHealthChecker.STATE_DOWN -> Text(
                        "● OFFLINE",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF9AA3B2)
                    )
                }
                Text(
                    shortHost(channel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ChannelDetailDialog(
    channel: Channel,
    onPlay: () -> Unit,
    onClose: () -> Unit,
    onRename: (String) -> Unit,
    onCategory: (String) -> Unit,
    onDelete: () -> Unit
) {
    var title by remember(channel.id) { mutableStateOf(channel.title) }
    var confirmDelete by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onClose) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(displayTitle(channel), style = MaterialTheme.typography.headlineSmall)
                Text(
                    "${channel.category} · ${channel.type.ifEmpty { "STREAM" }}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("URL", style = MaterialTheme.typography.labelMedium)
                Text(channel.url, style = MaterialTheme.typography.bodyMedium)
                if (channel.referer.isNotEmpty()) {
                    Text("Referer", style = MaterialTheme.typography.labelMedium)
                    Text(channel.referer, style = MaterialTheme.typography.bodyMedium)
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Category", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(Schema.ASSIGNABLE_CATEGORIES) { category ->
                        TextButton(onClick = { onCategory(category) }) {
                            Text(
                                category,
                                color = if (category == channel.category) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
                if (confirmDelete) {
                    Text(
                        "Delete this channel? After the next sync it stays deleted on every device.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = onDelete) { Text("Delete") }
                        Button(onClick = { confirmDelete = false }) { Text("Cancel") }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = onPlay) { Text("Play") }
                        Button(onClick = { onRename(title) }) { Text("Rename") }
                        Button(onClick = { confirmDelete = true }) { Text("Delete") }
                        Button(onClick = onClose) { Text("Close") }
                    }
                }
            }
        }
    }
}

/* ---------- Settings screen ---------- */

@Composable
private fun SettingsScreen(
    state: NooksteadAppState,
    onBack: () -> Unit,
    onForgot: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(state.deviceName) }
    var confirmForget by remember { mutableStateOf(false) }
    BackHandler { onBack() }
    var cloudUrl by remember { mutableStateOf(state.cloudConfig.baseUrl) }
    var cloudAnon by remember { mutableStateOf(state.cloudConfig.anonKey) }
    var cloudEmail by remember { mutableStateOf(state.cloudSession?.email.orEmpty()) }
    var cloudPassword by remember { mutableStateOf("") }
    var cloudBusy by remember { mutableStateOf(false) }
    var cloudError by remember { mutableStateOf<String?>(null) }
    var cloudMessage by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    var fileError by remember { mutableStateOf<String?>(null) }
    var fileMessage by remember { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val text = state.exportLibraryJson()
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)
                            ?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                            ?: throw IOException("Could not open the selected file")
                    }
                    fileError = null
                    fileMessage = "Library exported"
                } catch (e: Throwable) {
                    fileError = e.message ?: "Export failed"
                }
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val text = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)
                            ?.bufferedReader()
                            ?.use { it.readText() }
                            ?: throw IOException("Could not read the selected file")
                    }
                    val stats = state.importLibrary(text)
                    fileError = null
                    fileMessage = "Imported: ${stats.added} added, ${stats.updated} updated"
                } catch (e: Throwable) {
                    fileError = e.message ?: "Import failed"
                }
            }
        }
    }

    fun signInCloud() {
        if (cloudBusy) return
        cloudBusy = true
        cloudError = null
        cloudMessage = null
        scope.launch {
            try {
                state.signInCloud(cloudUrl, cloudAnon, cloudEmail, cloudPassword)
                cloudPassword = ""
                cloudMessage = "Signed in to cloud sync"
            } catch (e: Throwable) {
                cloudError = e.message ?: "Cloud sign-in failed"
            } finally {
                cloudBusy = false
            }
        }
    }

    fun syncCloud() {
        if (cloudBusy) return
        cloudBusy = true
        cloudError = null
        cloudMessage = null
        scope.launch {
            try {
                val stats = state.syncCloud()
                cloudMessage = if (stats != null) {
                    "Cloud sync: ${stats.added} added, ${stats.updated} updated"
                } else {
                    "Cloud sync complete"
                }
            } catch (e: Throwable) {
                cloudError = e.message ?: "Cloud sync failed"
            } finally {
                cloudBusy = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text("Device name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { state.renameDevice(name) }) { Text("Save name") }
            Button(onClick = onBack) { Text("Back") }
        }
        Spacer(Modifier.height(20.dp))
        Text(
            "Desktop: ${state.pairing?.desktopName ?: "none"} (${state.pairing?.baseUrl ?: "?"})",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(20.dp))
        Text("Cloud sync (optional)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Same library through your own Supabase project. Off unless you sign in.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
        if (state.cloudSession != null) {
            Text(
                "Signed in as ${state.cloudSession?.email} · ${state.cloudConfig.baseUrl}",
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = ::syncCloud, enabled = !cloudBusy) {
                    Text(if (cloudBusy) "Syncing…" else "Sync cloud now")
                }
                Button(onClick = { state.signOutCloud() }) { Text("Sign out") }
            }
        } else {
            OutlinedTextField(
                value = cloudUrl,
                onValueChange = { cloudUrl = it },
                label = { Text("Cloud URL") },
                placeholder = { Text("https://your-project.supabase.co") },
                singleLine = true,
                enabled = !cloudBusy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = cloudAnon,
                onValueChange = { cloudAnon = it },
                label = { Text("Anon key") },
                singleLine = true,
                enabled = !cloudBusy,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = cloudEmail,
                onValueChange = { cloudEmail = it },
                label = { Text("Email") },
                singleLine = true,
                enabled = !cloudBusy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = cloudPassword,
                onValueChange = { cloudPassword = it },
                label = { Text("Password") },
                singleLine = true,
                enabled = !cloudBusy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = ::signInCloud, enabled = !cloudBusy) {
                Text(if (cloudBusy) "Signing in…" else "Sign in")
            }
        }
        cloudError?.let { err ->
            Spacer(Modifier.height(8.dp))
            Text(err, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        cloudMessage?.let { msg ->
            Spacer(Modifier.height(8.dp))
            Text(msg, style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(20.dp))
        Text("File transfer", style = MaterialTheme.typography.titleMedium)
        Text(
            "Move the library as a JSON file, e.g. to a device on another network.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { exportLauncher.launch("nookstead-library.json") }) {
                Text("Export library…")
            }
            Button(onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }) {
                Text("Import library…")
            }
        }
        fileError?.let { err ->
            Spacer(Modifier.height(8.dp))
            Text(err, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        fileMessage?.let { msg ->
            Spacer(Modifier.height(8.dp))
            Text(msg, style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(20.dp))
        Text("Browser bridge (Firefox extension)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Lets the Stream URL Extractor extension send captured streams to this app on 127.0.0.1:47615.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
        var bridgeOn by remember { mutableStateOf(BridgePrefs.isOn(context)) }
        val requestNotifications = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { }
        Button(onClick = {
            val next = !bridgeOn
            if (next) {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                BridgeService.start(context)
            } else {
                BridgeService.stop(context)
            }
            BridgePrefs.setOn(context, next)
            bridgeOn = next
        }) { Text(if (bridgeOn) "Browser bridge: ON" else "Browser bridge: OFF") }
        Spacer(Modifier.height(20.dp))
        Text("App update", style = MaterialTheme.typography.titleMedium)
        Text(
            "Current version ${state.appVersion}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        var updateSource by remember { mutableStateOf(PUBLIC_UPDATE_FEED) }
        var updating by remember { mutableStateOf(false) }
        OutlinedTextField(
            value = updateSource,
            onValueChange = { updateSource = it },
            label = { Text("Update source (URL)") },
            placeholder = { Text(PUBLIC_UPDATE_FEED) },
            singleLine = true,
            enabled = !updating,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    if (updating) return@Button
                    updating = true
                    scope.launch {
                        try {
                            state.checkForUpdate(updateSource)
                        } finally {
                            updating = false
                        }
                    }
                },
                enabled = !updating
            ) {
                Text(if (updating) "Working…" else "Check for updates")
            }
            if (state.updateManifest != null) {
                Button(
                    onClick = {
                        if (updating) return@Button
                        updating = true
                        scope.launch {
                            try {
                                installUpdate(context, state, updateSource)
                            } finally {
                                updating = false
                            }
                        }
                    },
                    enabled = !updating
                ) {
                    Text("Download and install")
                }
            }
        }
        state.updateStatus.takeIf { it.isNotEmpty() }?.let {
            Spacer(Modifier.height(8.dp))
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.height(20.dp))
        Button(onClick = { confirmForget = true }) { Text("Reset connection") }
    }

    if (confirmForget) {
        Dialog(onDismissRequest = { confirmForget = false }) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Reset the connection?", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "This disconnects from the desktop and signs out of cloud sync. Your library stays on this device. Pair again to reconnect.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = {
                            confirmForget = false
                            state.resetConnection()
                            onForgot()
                        }) { Text("Reset") }
                        Button(onClick = { confirmForget = false }) { Text("Cancel") }
                    }
                }
            }
        }
    }
}

/* ---------- Shared pieces ---------- */

internal fun displayTitle(channel: Channel): String =
    channel.title.ifBlank { channel.channelName.ifBlank { "Untitled" } }

private fun shortHost(channel: Channel): String {
    val url = com.vtuli8709.nookstead.core.Schema.normalizeUrl(channel.url)
    return url.removePrefix("http://").removePrefix("https://").substringBefore('/')
}

private fun prettyTime(iso: String): String = Schema.formatLocalTime(iso)

/**
 * Downloads the advertised update and hands it to the system installer.
 * Android never installs silently: the user confirms in the system dialog.
 */
private suspend fun installUpdate(
    context: android.content.Context,
    state: NooksteadAppState,
    source: String
) {
    val file = state.downloadUpdate(source) ?: return
    if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
        context.startActivity(
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return
    }
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    context.startActivity(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}
