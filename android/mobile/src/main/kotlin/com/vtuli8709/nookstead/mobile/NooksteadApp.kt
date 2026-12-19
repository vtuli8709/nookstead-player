package com.vtuli8709.nookstead.mobile

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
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
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.sync.JoinQr
import com.vtuli8709.nookstead.core.sync.PairQr
import com.vtuli8709.nookstead.core.sync.PairQrPayload
import com.vtuli8709.nookstead.core.sync.SyncException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

private const val PUBLIC_UPDATE_FEED = "https://github.com/vtuli8709/nookstead-player/releases/latest/download"

enum class Screen { Pair, Library, Settings }

@Composable
fun NooksteadApp(incoming: String? = null) {
    val context = LocalContext.current
    val state = remember { NooksteadState.get(context) }
    var screen by remember { mutableStateOf(if (state.pairing == null) Screen.Pair else Screen.Library) }
    var prefill by remember { mutableStateOf<PairQrPayload?>(null) }

    // A nookstead:// link from a QR scan or browser: join an existing
    // connection, or prefill the pair screen with the desktop's address/code.
    LaunchedEffect(incoming) {
        val text = incoming ?: return@LaunchedEffect
        val join = JoinQr.decode(text)
        if (join != null) {
            try {
                state.joinConnection(join)
            } catch (_: Throwable) {
                // The pairing is saved anyway; the library screen can retry.
            }
            screen = Screen.Library
        } else {
            val pair = PairQr.decode(text)
            if (pair != null) {
                prefill = pair
                screen = Screen.Pair
            }
        }
    }

    // Restart the browser bridge after an app relaunch if it was left on.
    LaunchedEffect(Unit) {
        if (BridgePrefs.isOn(context)) BridgeService.start(context)
    }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            when (screen) {
                Screen.Pair -> PairScreen(state, prefill) {
                    prefill = null
                    screen = Screen.Library
                }
                Screen.Library -> LibraryScreen(state, onSettings = { screen = Screen.Settings })
                Screen.Settings -> SettingsScreen(state, onBack = { screen = Screen.Library }) { screen = Screen.Pair }
            }
        }
    }
}

/* ---------- Pair screen ---------- */

@Composable
private fun PairScreen(
    state: NooksteadAppState,
    initial: PairQrPayload?,
    onPaired: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var host by remember(initial) { mutableStateOf(initial?.hostInput ?: state.lastHost) }
    var code by remember(initial) { mutableStateOf(initial?.code ?: "") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents != null) {
            val join = JoinQr.decode(contents)
            if (join != null) {
                busy = true
                error = null
                scope.launch {
                    try {
                        state.joinConnection(join)
                        onPaired()
                    } catch (e: Throwable) {
                        error = e.message ?: "Could not use that code"
                    } finally {
                        busy = false
                    }
                }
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
    }
}

/* ---------- Library screen ---------- */

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LibraryScreen(state: NooksteadAppState, onSettings: () -> Unit) {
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
    var liveOnly by remember { mutableStateOf(true) }
    var checking by remember { mutableStateOf(false) }
    var checkProgress by remember { mutableStateOf("") }
    var confirmDeleteStates by remember { mutableStateOf<Set<String>?>(null) }
    val listState = rememberLazyListState()

    val allAlive = state.library.channels.filter { it.deletedAt == null }
    val channels = if (liveOnly) {
        allAlive.filter { it.health?.state == StreamHealthChecker.STATE_LIVE }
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

    // Background upkeep: check anything never checked or older than 15
    // minutes (capped so a huge library cannot stall the app), repeat while
    // the screen is open, and apply the 7-day expiry rule on entry.
    LaunchedEffect(Unit) {
        state.pruneExpired()
        while (true) {
            val current = state.library.channels.filter { it.deletedAt == null }
            val stale = current.filter {
                val checked = it.health?.checkedAt
                checked.isNullOrEmpty() ||
                    (Schema.parseMillis(checked) ?: 0L) < System.currentTimeMillis() - 15 * 60_000L
            }.take(80)
            if (stale.isNotEmpty() && !checking) checkLive(stale)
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
            Button(onClick = onSettings) { Text("Settings") }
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
        if (channels.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (liveOnly && allAlive.isNotEmpty()) {
                        "No live channels. Run Check live or turn Live only off."
                    } else {
                        "No channels yet. Pair with the desktop to pull its library."
                    }
                )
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
                        onPlay = { playingId = channel.id },
                        onDetails = { selectedId = channel.id }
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
private fun ChannelRow(channel: Channel, onPlay: (Channel) -> Unit, onDetails: (Channel) -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { onPlay(channel) },
                onLongClick = { onDetails(channel) }
            ),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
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
                when (health?.state) {
                    StreamHealthChecker.STATE_LIVE -> Text(
                        "● LIVE",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF4CAF50)
                    )
                    StreamHealthChecker.STATE_DOWN -> Text(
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
