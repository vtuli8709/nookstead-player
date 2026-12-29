package com.vtuli8709.nookstead.mobile

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.cloud.CloudConfig
import com.vtuli8709.nookstead.core.cloud.CloudException
import com.vtuli8709.nookstead.core.cloud.CloudSyncClient
import com.vtuli8709.nookstead.core.cloud.CloudSyncEngine
import com.vtuli8709.nookstead.core.expiry.ChannelExpiry
import com.vtuli8709.nookstead.core.health.StreamHealthChecker
import com.vtuli8709.nookstead.core.json.NooksteadJson
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.DeviceInfo
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.Library
import com.vtuli8709.nookstead.core.model.MergeStats
import com.vtuli8709.nookstead.core.storage.DeviceNames
import com.vtuli8709.nookstead.core.storage.FileLibraryStore
import com.vtuli8709.nookstead.core.storage.SharedPreferencesCloudStore
import com.vtuli8709.nookstead.core.storage.SharedPreferencesPairingStore
import com.vtuli8709.nookstead.core.sync.PairedDesktop
import com.vtuli8709.nookstead.core.sync.JoinPayload
import com.vtuli8709.nookstead.core.sync.PairingCode
import com.vtuli8709.nookstead.core.sync.SyncClient
import com.vtuli8709.nookstead.core.sync.SyncTarget
import com.vtuli8709.nookstead.core.update.UpdateClient
import com.vtuli8709.nookstead.core.update.UpdateManifest
import com.vtuli8709.nookstead.core.update.Version
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

const val APP_VERSION = "0.2.3"

/** App state shared by the phone composables. */
class NooksteadAppState(context: Context) {
    private val appContext = context.applicationContext
    private val pairingStore = SharedPreferencesPairingStore(appContext)
    private val libraryStore = FileLibraryStore(appContext)
    private val cloudStore = SharedPreferencesCloudStore(appContext)
    private val prefs = appContext.getSharedPreferences("nookstead-app", Context.MODE_PRIVATE)

    private val client = SyncClient(appVersion = APP_VERSION)
    private val cloudClient = CloudSyncClient()
    private val cloudEngine = CloudSyncEngine(cloudClient)
    private val healthChecker = StreamHealthChecker()

    /** Serializes LAN, cloud and automatic syncs. */
    private val syncMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var autoSyncJob: Job? = null

    var pairing by mutableStateOf(pairingStore.load())
        private set
    var library by mutableStateOf(libraryStore.load())
        private set
    var deviceName by mutableStateOf(
        prefs.getString(KEY_DEVICE_NAME, DeviceNames.defaultName())
            ?: DeviceNames.defaultName()
    )
        private set
    var lastSyncedAt by mutableStateOf(prefs.getString(KEY_LAST_SYNC, "") ?: "")
        private set
    var lastHost by mutableStateOf(prefs.getString(KEY_LAST_HOST, "") ?: "")
        private set
    var cloudConfig by mutableStateOf(cloudStore.loadConfig())
        private set
    var cloudSession by mutableStateOf(cloudStore.loadSession())
        private set

    suspend fun pair(hostInput: String, code: String): PairedDesktop {
        val base = SyncTarget.normalize(hostInput)
            ?: throw IllegalArgumentException("Enter the desktop's address, for example 192.168.1.20")
        val cleanCode = code.trim()
        if (!PairingCode.isWellFormed(cleanCode)) {
            throw IllegalArgumentException("The pairing code is six digits")
        }
        val result = withContext(Dispatchers.IO) {
            client.pair(base, cleanCode, deviceName, "android-phone")
        }

        val connection = PairedDesktop(
            baseUrl = base,
            token = result.token,
            deviceId = result.deviceId,
            desktopName = result.desktopName.ifEmpty { "Desktop" },
            pairedAt = Schema.nowIso()
        )
        withContext(Dispatchers.IO) {
            pairingStore.save(connection)
            libraryStore.save(result.library)
            prefs.edit().putString(KEY_LAST_HOST, base).apply()
        }
        pairing = connection
        library = result.library
        lastHost = base
        lastSyncedAt = Schema.nowIso()
        prefs.edit().putString(KEY_LAST_SYNC, lastSyncedAt).apply()
        return connection
    }

    /**
     * One round trip: pushes this device's library (tombstones included) and
     * adopts the merged result, which is the pull.
     */
    suspend fun syncNow(): MergeStats? = syncMutex.withLock {
        val connection = pairing
        if (connection == null) {
            if (cloudSession != null) return@withLock syncCloudLocked()
            throw IllegalStateException("Not connected to a desktop")
        }
        val local = library
        val result = withContext(Dispatchers.IO) {
            client.push(
                connection.baseUrl,
                connection.token,
                local,
                DeviceInfo(name = deviceName, app = "Nookstead Player", version = APP_VERSION)
            )
        }
        val merged = keepLocalHealth(MergeEngine.mergeLibraries(local, result.library).library)
        withContext(Dispatchers.IO) {
            libraryStore.save(merged)
        }
        library = merged
        lastSyncedAt = Schema.nowIso()
        prefs.edit().putString(KEY_LAST_SYNC, lastSyncedAt).apply()
        result.stats
    }

    /**
     * Health is device-local, so a merge must not roll back the check results
     * that arrived while the sync's network round trip was in flight.
     */
    private fun keepLocalHealth(merged: Library): Library {
        var next = merged
        for (channel in library.channels) {
            val health = channel.health ?: continue
            next = MergeEngine.setHealth(next, channel.id, health)
        }
        return next
    }

    /**
     * Converges the devices shortly after a local change, so counts do not
     * drift between the app and the desktop. Silent: the manual sync shows
     * errors.
     */
    private fun scheduleAutoSync() {
        if (pairing == null && cloudSession == null) return
        autoSyncJob?.cancel()
        autoSyncJob = scope.launch {
            delay(1_500)
            try {
                syncNow()
            } catch (_: Throwable) {
                // Offline or unreachable: the next manual sync retries.
            }
        }
    }

    fun renameDevice(name: String) {
        val clean = name.trim().take(60).ifEmpty { DeviceNames.defaultName() }
        deviceName = clean
        prefs.edit().putString(KEY_DEVICE_NAME, clean).apply()
    }

    suspend fun renameChannel(identity: String, title: String) {
        updateLibrary { MergeEngine.rename(it, identity, title) }
    }

    suspend fun setChannelCategory(identity: String, category: String) {
        updateLibrary { MergeEngine.setCategory(it, identity, category) }
    }

    suspend fun deleteChannel(identity: String) {
        updateLibrary { MergeEngine.remove(it, identity) }
    }

    suspend fun deleteChannels(identities: Collection<String>) {
        if (identities.isEmpty()) return
        val ids = identities.toSet()
        updateLibrary { lib ->
            var next = lib
            for (id in ids) {
                next = MergeEngine.remove(next, id)
            }
            next
        }
    }

    /**
     * Re-checks the given channels and stores the results locally. Health is
     * advisory and never merged across devices. Returns how many are live.
     */
    suspend fun refreshHealth(
        channels: List<Channel>,
        concurrency: Int = 4,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Int {
        val targets = channels.filter { it.url.isNotBlank() }
        if (targets.isEmpty()) return 0
        val checker = healthChecker
        val done = AtomicInteger(0)
        val results = coroutineScope {
            val permits = Semaphore(concurrency)
            targets.map { channel ->
                async(Dispatchers.IO) {
                    permits.withPermit {
                        val health = checker.check(channel)
                        val count = done.incrementAndGet()
                        // Apply as they arrive so the badges update live.
                        withContext(Dispatchers.Main) {
                            val previous = library.channels.firstOrNull { it.id == channel.id }?.health
                            library = MergeEngine.setHealth(
                                library,
                                channel.id,
                                ChannelExpiry.withExpiry(previous, health)
                            )
                            onProgress(count, targets.size)
                        }
                        channel.id to health
                    }
                }
            }.awaitAll()
        }
        // Anything that has stayed expired for a week is tombstoned, so the
        // delete syncs to every device.
        val pruned = ChannelExpiry.prune(library)
        withContext(Dispatchers.IO) {
            libraryStore.save(pruned.library)
        }
        library = pruned.library
        return results.count { it.second.state == StreamHealthChecker.STATE_LIVE }
    }

    /** Runs the 7-day expiry rule without a fresh check (e.g. on app open). */
    suspend fun pruneExpired(): Int {
        val pruned = ChannelExpiry.prune(library)
        if (pruned.removed == 0) return 0
        withContext(Dispatchers.IO) {
            libraryStore.save(pruned.library)
        }
        library = pruned.library
        return pruned.removed
    }

    /** Tombstones every channel whose last check said it is offline. */
    suspend fun deleteExpired(): Int = deleteByStates(ChannelExpiry.DELETABLE_EXPIRED)

    /** Tombstones channels the stream server refuses (needs a session). */
    suspend fun deleteRestricted(): Int = deleteByStates(ChannelExpiry.DELETABLE_RESTRICTED)

    /** Tombstones every alive channel whose health state is in [states]. */
    suspend fun deleteByStates(states: Set<String>): Int {
        val result = ChannelExpiry.tombstone(library, states)
        if (result.removed == 0) return 0
        withContext(Dispatchers.IO) {
            libraryStore.save(result.library)
        }
        library = result.library
        scheduleAutoSync()
        return result.removed
    }

    private suspend fun updateLibrary(transform: (Library) -> Library) {
        val next = transform(library)
        withContext(Dispatchers.IO) {
            libraryStore.save(next)
        }
        library = next
        scheduleAutoSync()
    }

    /** Full library as an export envelope, tombstones included. */
    fun exportLibraryJson(): String = NooksteadJson.exportJson(
        library,
        DeviceInfo(name = deviceName, app = "Nookstead Player", version = APP_VERSION),
        includeTombstones = true
    ).toString(2)

    /** Merge an exported file into this device's library (file transport). */
    suspend fun importLibrary(text: String): MergeStats {
        val incoming = NooksteadJson.parseLibrary(text)
        val result = MergeEngine.mergeLibraries(library, incoming)
        withContext(Dispatchers.IO) {
            libraryStore.save(result.library)
        }
        library = result.library
        scheduleAutoSync()
        return result.stats
    }

    /** One-shot message for the library screen (e.g. a join that couldn't sync). */
    var notice by mutableStateOf<String?>(null)

    fun clearNotice() {
        notice = null
    }

    private val updateClient = UpdateClient()

    /** This build's versionName, for the update check. */
    val appVersion: String = try {
        @Suppress("DEPRECATION")
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName.orEmpty()
    } catch (_: Exception) {
        ""
    }

    var updateManifest by mutableStateOf<UpdateManifest?>(null)
        private set
    var updateStatus by mutableStateOf("")
        private set

    /** Checks the update source; returns the manifest when a newer build exists. */
    suspend fun checkForUpdate(source: String): UpdateManifest? {
        updateStatus = "Checking…"
        return try {
            val manifest = withContext(Dispatchers.IO) { updateClient.fetchManifest(source) }
            if (Version.isNewer(manifest.version, appVersion)) {
                updateManifest = manifest
                updateStatus = "Update available: ${manifest.version}"
                manifest
            } else {
                updateManifest = null
                updateStatus = "You are up to date ($appVersion)"
                null
            }
        } catch (e: Throwable) {
            updateManifest = null
            updateStatus = "Check failed: " + (e.message ?: "unknown")
            null
        }
    }

    /** Downloads the advertised APK into the cache and returns it. */
    suspend fun downloadUpdate(source: String): java.io.File? {
        val manifest = updateManifest ?: return null
        updateStatus = "Downloading ${manifest.version}…"
        return try {
            val dir = java.io.File(appContext.cacheDir, "updates")
            val file = withContext(Dispatchers.IO) {
                updateClient.downloadApk(source, manifest, dir)
            }
            updateStatus = "Downloaded ${manifest.version}"
            file
        } catch (e: Throwable) {
            updateStatus = "Download failed: " + (e.message ?: "unknown")
            null
        }
    }

    /**
     * Adds streams the browser extension captured (bridge thread), so the
     * update is posted to the main thread. Returns how many were accepted.
     */
    suspend fun upsertSharedUrl(text: String): Channel {
        val url = extractSharedUrl(text)
        require(url.isNotBlank()) { "No stream link found" }
        return upsertSharedChannel(url = url, title = url.substringAfterLast('/').substringBefore('?').ifBlank { "Shared stream" }, referer = "", origin = "", type = "")
    }

    suspend fun upsertSharedChannel(url: String, title: String, referer: String, origin: String, type: String): Channel {
        val cleanUrl = url.trim()
        require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) { "No stream link found" }
        val now = Schema.nowIso()
        val channel = Channel(
            id = Schema.newId(),
            url = cleanUrl,
            title = title.ifBlank { cleanUrl.substringAfterLast('/').substringBefore('?').ifBlank { "Shared stream" } },
            type = type,
            referer = referer,
            origin = origin,
            source = "shared",
            savedAt = now,
            updatedAt = now
        )
        var saved = channel
        updateLibrary { lib ->
            val next = MergeEngine.upsert(lib, channel)
            val idx = MergeEngine.findIndex(next.channels, channel.url)
            if (idx >= 0) saved = next.channels[idx]
            next
        }
        return saved
    }

    /**
     * Saves a stream found in the in-app browser. Page URL is kept as the
     * Referer and its origin as the Origin header, same as the desktop
     * capture pipeline, so playback works on hosts that require them.
     */
    suspend fun upsertBrowserStream(
        url: String,
        title: String,
        type: String,
        pageUrl: String,
        source: String = "browser"
    ): Channel {
        val cleanUrl = url.trim()
        require(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) { "No stream link found" }
        val page = pageUrl.trim().substringBefore('#')
        val cleanType = type.trim().uppercase()
        val cleanTitle = title.trim().take(160).ifEmpty {
            com.vtuli8709.nookstead.mobile.browser.StreamDetector.defaultTitleFor(cleanUrl, cleanType)
        }
        val now = Schema.nowIso()
        val channel = Channel(
            id = Schema.newId(),
            url = cleanUrl,
            title = cleanTitle,
            channelName = cleanTitle,
            pageTitle = cleanTitle,
            pageUrl = page,
            type = cleanType,
            referer = page,
            origin = if (page.isNotEmpty()) {
                com.vtuli8709.nookstead.mobile.browser.StreamDetector.originOf(page)
            } else {
                com.vtuli8709.nookstead.mobile.browser.StreamDetector.originOf(cleanUrl)
            },
            source = source,
            savedAt = now,
            updatedAt = now
        )
        var saved = channel
        updateLibrary { lib ->
            val next = MergeEngine.upsert(lib, channel)
            val idx = MergeEngine.findIndex(next.channels, channel.url)
            if (idx >= 0) saved = next.channels[idx]
            next
        }
        return saved
    }

    private fun extractSharedUrl(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val direct = trimmed.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
        if (direct != null) return direct.split(Regex("\\s+")).first()
        val match = Regex("https?://[^\\s\"'<>]+").find(trimmed)
        return match?.value ?: ""
    }

    fun addCapturedStreams(items: List<org.json.JSONObject>): Int {
        val channels = items.mapNotNull { NooksteadJson.channelFromCapture(it) }
        if (channels.isEmpty()) return 0
        scope.launch {
            updateLibrary { lib ->
                var next = lib
                for (channel in channels) next = MergeEngine.upsert(next, channel)
                next
            }
        }
        return channels.size
    }

    /**
     * Drops every connection (desktop pairing and cloud sign-in) but keeps
     * the library on this device.
     */
    fun resetConnection() {
        pairingStore.clear()
        cloudStore.clearSession()
        pairing = null
        cloudSession = null
        lastSyncedAt = ""
        prefs.edit().remove(KEY_LAST_SYNC).apply()
    }

    /**
     * Adopts a connection shared by another paired device (the TV's QR) and
     * syncs right away. Sync failures do not undo the saved pairing.
     */
    suspend fun joinConnection(join: JoinPayload): MergeStats? {
        val connection = join.toPairedDesktop(Schema.nowIso())
        withContext(Dispatchers.IO) {
            pairingStore.save(connection)
        }
        pairing = connection
        lastHost = connection.baseUrl
        prefs.edit().putString(KEY_LAST_HOST, connection.baseUrl).apply()
        return try {
            syncNow()
        } catch (e: Throwable) {
            notice = "Joined the connection, but the desktop could not be reached. Press Sync now to retry."
            null
        }
    }

    /** Signs in to the optional cloud account; the password is not stored. */
    suspend fun signInCloud(baseUrl: String, anonKey: String, email: String, password: String) {
        val config = CloudConfig(
            baseUrl = CloudConfig.normalizeBase(baseUrl),
            anonKey = anonKey.trim()
        )
        if (!config.isConfigured) {
            throw IllegalArgumentException("Enter the cloud URL and anon key")
        }
        if (email.isBlank() || password.isEmpty()) {
            throw IllegalArgumentException("Enter the account email and password")
        }
        val session = withContext(Dispatchers.IO) { cloudClient.signIn(config, email, password) }
        if (session.accessToken.isEmpty() || session.refreshToken.isEmpty() || session.userId.isEmpty()) {
            throw IllegalStateException("The cloud did not accept the sign-in")
        }
        withContext(Dispatchers.IO) {
            cloudStore.saveConfig(config)
            cloudStore.saveSession(session)
        }
        cloudConfig = config
        cloudSession = session
    }

    fun signOutCloud() {
        cloudStore.clearSession()
        cloudSession = null
    }

    /**
     * Pull-merge-push against the account's cloud row. Refreshes the token
     * when it is about to expire or was rejected, then retries once.
     */
    suspend fun syncCloud(): MergeStats? = syncMutex.withLock { syncCloudLocked() }

    private suspend fun syncCloudLocked(): MergeStats? {
        var session = cloudSession
            ?: throw IllegalStateException("Not signed in to cloud sync")
        val config = cloudConfig
        if (session.isExpired()) {
            session = withContext(Dispatchers.IO) { cloudClient.refresh(config, session) }
            withContext(Dispatchers.IO) { cloudStore.saveSession(session) }
            cloudSession = session
        }
        val local = library
        val result = try {
            withContext(Dispatchers.IO) { cloudEngine.sync(config, session, local, deviceName) }
        } catch (e: CloudException) {
            if (e.status != 401) throw e
            session = withContext(Dispatchers.IO) { cloudClient.refresh(config, session) }
            withContext(Dispatchers.IO) { cloudStore.saveSession(session) }
            cloudSession = session
            withContext(Dispatchers.IO) { cloudEngine.sync(config, session, local, deviceName) }
        }
        val synced = keepLocalHealth(result.library)
        withContext(Dispatchers.IO) {
            libraryStore.save(synced)
        }
        library = synced
        lastSyncedAt = Schema.nowIso()
        prefs.edit().putString(KEY_LAST_SYNC, lastSyncedAt).apply()
        return result.stats
    }

    private companion object {
        const val KEY_DEVICE_NAME = "deviceName"
        const val KEY_LAST_SYNC = "lastSyncedAt"
        const val KEY_LAST_HOST = "lastHost"
    }
}
