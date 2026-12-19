package com.vtuli8709.nookstead.tv

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.expiry.ChannelExpiry
import com.vtuli8709.nookstead.core.health.StreamHealthChecker
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.sync.JoinPayload
import com.vtuli8709.nookstead.core.sync.JoinQr
import com.vtuli8709.nookstead.core.sync.SyncException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

enum class Screen { Pair, Library, Settings }

@Composable
fun NooksteadApp() {
    val context = LocalContext.current
    val state = remember { NooksteadAppState(context.applicationContext) }
    var screen by remember { mutableStateOf(if (state.pairing == null) Screen.Pair else Screen.Library) }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            when (screen) {
                Screen.Pair -> PairScreen(state) { screen = Screen.Library }
                Screen.Library -> LibraryScreen(state, onSettings = { screen = Screen.Settings })
                Screen.Settings -> SettingsScreen(state, onBack = { screen = Screen.Library }) { screen = Screen.Pair }
            }
        }
    }
}

/* ---------- Pair screen ---------- */

@Composable
private fun PairScreen(state: NooksteadAppState, onPaired: () -> Unit) {
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf(state.lastHost) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val hostFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) { hostFocus.requestFocus() }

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
                error = "Could not reach ${host}. Check the address and that Sync is open on the desktop."
            } catch (e: Throwable) {
                error = e.message ?: "Something went wrong"
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 64.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("Nookstead Player", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text("Connect to the desktop that runs Nookstead Player", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(40.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            TvField(
                label = "Desktop address",
                value = host,
                placeholder = "192.168.1.20",
                keyboardType = KeyboardType.Uri,
                enabled = !busy,
                modifier = Modifier.weight(1f),
                focusRequester = hostFocus
            ) { host = it }
            TvField(
                label = "Pairing code",
                value = code,
                placeholder = "000000",
                keyboardType = KeyboardType.NumberPassword,
                enabled = !busy,
                modifier = Modifier.width(280.dp)
            ) { code = it.filter(Char::isDigit).take(6) }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "On the desktop: open Sync, then Show pairing code. The code expires after two minutes.",
            style = MaterialTheme.typography.bodySmall
        )
        error?.let { err ->
            Spacer(Modifier.height(16.dp))
            Text(err, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(28.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TvButton(onClick = ::connect, enabled = !busy && code.length == 6 && host.isNotBlank()) {
                Text(if (busy) "Connecting…" else "Connect")
            }
            if (state.lastHost.isNotEmpty() && host != state.lastHost) {
                TvButton(onClick = { host = state.lastHost }) { Text("Use last address") }
            }
        }
        Spacer(Modifier.height(24.dp))
        Text("Connecting as ${state.deviceName}", style = MaterialTheme.typography.bodySmall)
    }
}

/* ---------- Library screen ---------- */

@Composable
private fun LibraryScreen(state: NooksteadAppState, onSettings: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var playingId by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(true) }
    var showQr by remember { mutableStateOf(false) }
    var liveOnly by remember { mutableStateOf(true) }
    var checking by remember { mutableStateOf(false) }
    var checkProgress by remember { mutableStateOf("") }
    var confirmDeleteExpired by remember { mutableStateOf(false) }
    val syncFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        // Give the remote something to start from; without it the first
        // direction press decides focus unpredictably.
        syncFocus.requestFocus()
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
            when {
                e.status == 401 -> error = "This device was unpaired on the desktop. Pair again."
                e.status == 403 -> error = e.message
                else -> error = e.message
            }
        } catch (e: IOException) {
            error = "Could not reach the desktop. Make sure Nookstead Player is running on it and both are on the same Wi-Fi."
        } catch (e: Throwable) {
            error = e.message ?: "Sync failed"
        } finally {
            busy = false
        }
    }

    val allAlive = state.library.channels.filter { it.deletedAt == null }
    val channels = if (liveOnly) {
        allAlive.filter { it.health?.state == StreamHealthChecker.STATE_LIVE }
    } else {
        allAlive
    }
    val playing = playingId?.let { id -> state.library.channels.firstOrNull { it.id == id } }
    val expiredCount = allAlive.count { it.health?.state == StreamHealthChecker.STATE_DOWN }

    fun play(channel: Channel) {
        if (ChannelExpiry.isExpired(channel)) {
            error = "This channel is expired. Turn Live only off to see it, or delete it."
            return
        }
        playingId = channel.id
        expanded = true
    }

    fun switchChannel(delta: Int) {
        val list = channels.ifEmpty { allAlive }
        if (list.isEmpty()) return
        val index = list.indexOfFirst { it.id == playingId }
        val next = if (index < 0) list.first() else list[(index + delta + list.size) % list.size]
        playingId = next.id
    }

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
    // minutes (capped so a huge library cannot stall the TV), repeat while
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
        if (!expanded || playing == null) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 56.dp, vertical = 36.dp)
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Text("Nookstead Player", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        "${channels.size} channels · ${state.pairing?.desktopName ?: "?"}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    TvButton(
                        onClick = { scope.launch { sync() } },
                        enabled = !busy,
                        modifier = Modifier.focusRequester(syncFocus)
                    ) {
                        Text(if (busy) "Syncing…" else "Sync now")
                    }
                    TvButton(onClick = { showQr = true }) { Text("Show QR") }
                    TvButton(onClick = onSettings) { Text("Settings") }
                    TvButton(onClick = { checkLive(allAlive) }, enabled = !checking && allAlive.isNotEmpty()) {
                        Text(if (checking) "Checking $checkProgress…" else "Check live")
                    }
                    TvButton(onClick = { liveOnly = !liveOnly }) {
                        Text(if (liveOnly) "Live only: ON" else "Live only: OFF")
                    }
                    if (expiredCount > 0) {
                        TvButton(onClick = { confirmDeleteExpired = true }) {
                            Text("Delete expired ($expiredCount)")
                        }
                    }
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
                Spacer(Modifier.height(16.dp))
                if (channels.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            if (liveOnly) "No live channels. Run Check live or turn the filter off."
                            else "No channels yet. Pair with the desktop to pull its library."
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(channels, key = { it.id }) { channel ->
                            ChannelRow(
                                channel = channel,
                                onPlay = { play(channel) },
                                onDetails = { selectedId = channel.id }
                            )
                        }
                    }
                }
            }
        }

        playing?.let { channel ->
            Box(
                modifier = if (expanded) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 170.dp, end = 28.dp)
                        .width(420.dp)
                        .height(236.dp)
                }
            ) {
                PlayerScreen(
                    channel = channel,
                    expanded = expanded,
                    onToggleExpanded = { expanded = !expanded },
                    onNext = { switchChannel(1) },
                    onPrev = { switchChannel(-1) },
                    onClose = {
                        playingId = null
                        expanded = true
                    },
                    modifier = Modifier.fillMaxSize()
                )
                if (!expanded) {
                    Box(
                        Modifier
                            .matchParentSize()
                            .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp))
                            .clickable { expanded = true }
                    )
                }
            }
        }
    }

    BackHandler(enabled = playing != null && !expanded) {
        playingId = null
    }

    selectedId?.let { id ->
        state.library.channels.firstOrNull { it.id == id }?.let { channel ->
            ChannelDetailDialog(
                channel = channel,
                onPlay = {
                    selectedId = null
                    play(channel)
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

    if (showQr) {
        val closeFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { closeFocus.requestFocus() }
        Dialog(onDismissRequest = { showQr = false }) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    modifier = Modifier.width(560.dp).padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Connect another device", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "On your phone, open Nookstead Player and tap Scan QR from the desktop.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    val pairing = state.pairing
                    val qr = remember(pairing?.baseUrl, pairing?.token, pairing?.deviceId) {
                        pairing?.let {
                            encodeQr(
                                JoinQr.encode(
                                    JoinPayload(
                                        baseUrl = it.baseUrl,
                                        token = it.token,
                                        deviceId = it.deviceId,
                                        desktopName = it.desktopName
                                    )
                                )
                            )
                        }
                    }
                    if (qr != null) {
                        Image(
                            bitmap = qr.asImageBitmap(),
                            contentDescription = "Connection QR code",
                            modifier = Modifier.size(360.dp)
                        )
                    } else {
                        Text("Pair with a desktop first.")
                    }
                    Text(
                        "The code shares this device's connection. Keep it on screen only while connecting.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TvButton(onClick = { showQr = false }, modifier = Modifier.focusRequester(closeFocus)) { Text("Close") }
                }
            }
        }
    }

    if (confirmDeleteExpired) {
        Dialog(onDismissRequest = { confirmDeleteExpired = false }) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    modifier = Modifier.width(520.dp).padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Delete expired channels?", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "$expiredCount channel(s) were last checked and found offline. They are removed on every device after the next sync.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    val cancelFocus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { cancelFocus.requestFocus() }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvButton(onClick = {
                            confirmDeleteExpired = false
                            scope.launch {
                                val removed = state.deleteExpired()
                                message = "$removed expired channel(s) deleted"
                            }
                        }) { Text("Delete") }
                        TvButton(
                            onClick = { confirmDeleteExpired = false },
                            modifier = Modifier.focusRequester(cancelFocus)
                        ) { Text("Cancel") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelRow(channel: Channel, onPlay: (Channel) -> Unit, onDetails: (Channel) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val health = channel.health
    val badge = when (health?.state) {
        StreamHealthChecker.STATE_LIVE -> "● LIVE" to Color(0xFF4CAF50)
        StreamHealthChecker.STATE_DOWN -> "● OFFLINE" to Color(0xFF9AA3B2)
        else -> "" to Color.Unspecified
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                2.dp,
                if (focused) MaterialTheme.colorScheme.primary else Color.Transparent,
                RoundedCornerShape(8.dp)
            )
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = { onPlay(channel) },
                onLongClick = { onDetails(channel) }
            ),
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(displayTitle(channel), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${channel.category} · ${channel.type.ifEmpty { "STREAM" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                if (badge.first.isNotEmpty()) {
                    Text(badge.first, style = MaterialTheme.typography.bodySmall, color = badge.second)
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
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { playFocus.requestFocus() }
    Dialog(onDismissRequest = onClose) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier.width(720.dp).padding(28.dp),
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
                Spacer(Modifier.height(4.dp))
                TvField(
                    label = "Title",
                    value = title,
                    placeholder = displayTitle(channel),
                    keyboardType = KeyboardType.Text,
                    enabled = true,
                    modifier = Modifier.fillMaxWidth()
                ) { title = it }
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
                Spacer(Modifier.height(8.dp))
                if (confirmDelete) {
                    Text(
                        "Delete this channel? After the next sync it stays deleted on every device.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    val cancelFocus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { cancelFocus.requestFocus() }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvButton(onClick = onDelete) { Text("Delete") }
                        TvButton(
                            onClick = { confirmDelete = false },
                            modifier = Modifier.focusRequester(cancelFocus)
                        ) { Text("Cancel") }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvButton(onClick = onPlay, modifier = Modifier.focusRequester(playFocus)) { Text("Play") }
                        TvButton(onClick = { onRename(title) }) { Text("Rename") }
                        TvButton(onClick = { confirmDelete = true }) { Text("Delete") }
                        TvButton(onClick = onClose) { Text("Close") }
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
                    context.contentResolver.openOutputStream(uri)
                        ?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: throw IOException("Could not open the selected file")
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
                    val text = context.contentResolver.openInputStream(uri)
                        ?.bufferedReader()
                        ?.use { it.readText() }
                        ?: throw IOException("Could not read the selected file")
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
            .padding(horizontal = 64.dp, vertical = 40.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(24.dp))
        TvField(
            label = "Device name",
            value = name,
            placeholder = state.deviceName,
            keyboardType = KeyboardType.Text,
            enabled = true,
            modifier = Modifier.width(560.dp)
        ) { name = it }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            TvButton(onClick = { state.renameDevice(name) }) { Text("Save name") }
            TvButton(onClick = onBack) { Text("Back") }
        }
        Spacer(Modifier.height(24.dp))
        Text(
            "Desktop: ${state.pairing?.desktopName ?: "none"} (${state.pairing?.baseUrl ?: "?"})",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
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
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvButton(onClick = ::syncCloud, enabled = !cloudBusy) {
                    Text(if (cloudBusy) "Syncing…" else "Sync cloud now")
                }
                TvButton(onClick = { state.signOutCloud() }) { Text("Sign out") }
            }
        } else {
            TvField(
                label = "Cloud URL",
                value = cloudUrl,
                placeholder = "https://your-project.supabase.co",
                keyboardType = KeyboardType.Uri,
                enabled = !cloudBusy,
                modifier = Modifier.width(640.dp)
            ) { cloudUrl = it }
            Spacer(Modifier.height(12.dp))
            TvField(
                label = "Anon key",
                value = cloudAnon,
                placeholder = "eyJhbGciOi…",
                keyboardType = KeyboardType.Text,
                enabled = !cloudBusy,
                modifier = Modifier.width(640.dp)
            ) { cloudAnon = it }
            Spacer(Modifier.height(12.dp))
            TvField(
                label = "Email",
                value = cloudEmail,
                placeholder = "you@example.com",
                keyboardType = KeyboardType.Email,
                enabled = !cloudBusy,
                modifier = Modifier.width(640.dp)
            ) { cloudEmail = it }
            Spacer(Modifier.height(12.dp))
            TvField(
                label = "Password",
                value = cloudPassword,
                placeholder = "Account password",
                keyboardType = KeyboardType.Password,
                enabled = !cloudBusy,
                modifier = Modifier.width(640.dp)
            ) { cloudPassword = it }
            Spacer(Modifier.height(12.dp))
            TvButton(onClick = ::signInCloud, enabled = !cloudBusy) {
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
        Spacer(Modifier.height(24.dp))
        Text("File transfer", style = MaterialTheme.typography.titleMedium)
        Text(
            "Move the library as a JSON file, e.g. to a device on another network.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))
        val canPickFiles = remember {
            context.packageManager.resolveActivity(
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply { type = "application/json" },
                0
            ) != null
        }
        if (canPickFiles) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                TvButton(onClick = {
                    try {
                        exportLauncher.launch("nookstead-library.json")
                    } catch (_: Exception) {
                        fileError = "This device has no file picker. Use LAN or cloud sync instead."
                    }
                }) {
                    Text("Export library…")
                }
                TvButton(onClick = {
                    try {
                        importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    } catch (_: Exception) {
                        fileError = "This device has no file picker. Use LAN or cloud sync instead."
                    }
                }) {
                    Text("Import library…")
                }
            }
        } else {
            Text(
                "This device has no file picker. Use LAN or cloud sync instead.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        fileError?.let { err ->
            Spacer(Modifier.height(8.dp))
            Text(err, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        fileMessage?.let { msg ->
            Spacer(Modifier.height(8.dp))
            Text(msg, style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.height(24.dp))
        TvButton(onClick = { confirmForget = true }) { Text("Reset connection") }
    }

    if (confirmForget) {
        Dialog(onDismissRequest = { confirmForget = false }) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    modifier = Modifier.width(420.dp).padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Reset the connection?", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "This disconnects from the desktop and signs out of cloud sync. Your library stays on this device. Pair again to reconnect.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    val cancelFocus = remember { FocusRequester() }
                    LaunchedEffect(Unit) { cancelFocus.requestFocus() }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TvButton(onClick = {
                            confirmForget = false
                            state.resetConnection()
                            onForgot()
                        }) { Text("Reset") }
                        TvButton(
                            onClick = { confirmForget = false },
                            modifier = Modifier.focusRequester(cancelFocus)
                        ) { Text("Cancel") }
                    }
                }
            }
        }
    }
}

/* ---------- Shared pieces ---------- */

@Composable
private fun TvField(
    label: String,
    value: String,
    placeholder: String,
    keyboardType: KeyboardType,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    onValueChange: (String) -> Unit
) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(8.dp))
        val interactionSource = remember { MutableInteractionSource() }
        val focused by interactionSource.collectIsFocusedAsState()
        val focusManager = LocalFocusManager.current
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    2.dp,
                    if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    RoundedCornerShape(8.dp)
                )
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge
                    .copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                interactionSource = interactionSource,
                keyboardOptions = KeyboardOptions(
                    keyboardType = keyboardType,
                    imeAction = ImeAction.Done
                ),
                // A TV remote has no Tab key: let Up/Down leave the field so
                // the buttons below stay reachable. Preview runs before the
                // text field consumes the key for cursor movement.
                modifier = Modifier
                    .fillMaxWidth()
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown &&
                            (event.key == Key.DirectionUp || event.key == Key.DirectionDown)
                        ) {
                            focusManager.moveFocus(
                                if (event.key == Key.DirectionDown) FocusDirection.Down else FocusDirection.Up
                            )
                            true
                        } else {
                            false
                        }
                    }
                    .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            )
            if (value.isEmpty()) {
                Text(placeholder, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

internal fun displayTitle(channel: Channel): String =
    channel.title.ifBlank { channel.channelName.ifBlank { "Untitled" } }

private fun shortHost(channel: Channel): String {
    val url = com.vtuli8709.nookstead.core.Schema.normalizeUrl(channel.url)
    return url.removePrefix("http://").removePrefix("https://").substringBefore('/')
}

private fun prettyTime(iso: String): String = Schema.formatLocalTime(iso)
