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
import kotlinx.coroutines.NonCancellable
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

const val APP_VERSION = "0.2.6"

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
    /** Serializes every read-modify-write of [library] (health, edits, syncs). */
    private val libraryMutex = Mutex()
    /** Bumped when the connection changes so in-flight syncs cannot write stale data. */
    private val connectionGeneration = AtomicInteger(0)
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
        // Pairing must not wipe channels saved on this device before pairing:
        // merge the desktop library with whatever is already here.
        connectionGeneration.incrementAndGet()
        autoSyncJob?.cancel()
        autoSyncJob = null
        val merged = libraryMutex.withLock {
            val current = library
            val next = withContext(Dispatchers.Default) {
                preserveLocalHealth(reconcileSyncResult(current, result.library), current)
            }
            withContext(Dispatchers.IO) {
                pairingStore.save(connection)
                libraryStore.save(next)
                prefs.edit().putString(KEY_LAST_HOST, base).apply()
            }
            library = next
            next
        }
        pairing = connection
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
        val generation = connectionGeneration.get()
        val local = library
        val result = withContext(Dispatchers.IO) {
            client.push(
                connection.baseUrl,
                connection.token,
                local,
                DeviceInfo(name = deviceName, app = "Nookstead Player", version = APP_VERSION)
            )
        }
        if (generation != connectionGeneration.get()) return@withLock null
        // Merge against the *current* library, not the snapshot we pushed:
        // edits or health results may have arrived during the round trip.
        val stats = libraryMutex.withLock {
            val current = library
            val merged = withContext(Dispatchers.Default) {
                preserveLocalHealth(reconcileSyncResult(current, result.library), current)
            }
            if (generation == connectionGeneration.get()) {
                withContext(Dispatchers.IO) { libraryStore.save(merged) }
                library = merged
            }
            result.stats
        }
        if (generation != connectionGeneration.get()) return@withLock null
        lastSyncedAt = Schema.nowIso()
        prefs.edit().putString(KEY_LAST_SYNC, lastSyncedAt).apply()
        stats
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
        updateLibrary { lib -> MergeEngine.removeMany(lib, ids) }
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
        val results = try {
            coroutineScope {
                val permits = Semaphore(concurrency)
                targets.map { channel ->
                    async(Dispatchers.IO) {
                        permits.withPermit {
                            val health = checker.check(channel)
                            val count = done.incrementAndGet()
                            // Apply as they arrive so the badges update live. setHealth
                            // is an in-place list copy (no migrate/finalize) and the
                            // mutation is serialized with edits and syncs.
                            withContext(Dispatchers.Main) {
                                libraryMutex.withLock {
                                    val current = library
                                    val previous = current.channels.firstOrNull { it.id == channel.id }?.health
                                    val updated = MergeEngine.setHealth(
                                        current,
                                        channel.id,
                                        ChannelExpiry.withExpiry(previous, health)
                                    )
                                    if (updated !== current) library = updated
                                }
                                onProgress(count, targets.size)
                            }
                            channel.id to health
                        }
                    }
                }.awaitAll()
            }
        } finally {
            // Persist whatever results arrived, even when the caller is
            // cancelled (e.g. playback starts and background checks stop).
            // Expired channels are only hidden; deleting them stays an
            // explicit user action (no silent 7-day tombstoning).
            withContext(NonCancellable + Dispatchers.Main) {
                libraryMutex.withLock {
                    if (done.get() > 0) {
                        val current = library
                        withContext(Dispatchers.IO) { libraryStore.save(current) }
                    }
                }
            }
        }
        return results.count { it.second.state == StreamHealthChecker.STATE_LIVE }
    }

    /** Runs the 7-day expiry rule on explicit request (never automatically). */
    suspend fun pruneExpired(): Int {
        val removed = libraryMutex.withLock {
            val current = library
            val pruned = withContext(Dispatchers.Default) { ChannelExpiry.prune(current) }
            if (pruned.removed > 0) {
                withContext(Dispatchers.IO) { libraryStore.save(pruned.library) }
                library = pruned.library
            }
            pruned.removed
        }
        if (removed > 0) scheduleAutoSync()
        return removed
    }

    /** Tombstones every channel whose last check said it is offline. */
    suspend fun deleteExpired(): Int = deleteByStates(ChannelExpiry.DELETABLE_EXPIRED)

    /** Tombstones channels the stream server refuses (needs a session). */
    suspend fun deleteRestricted(): Int = deleteByStates(ChannelExpiry.DELETABLE_RESTRICTED)

    /** Tombstones every alive channel whose health state is in [states]. */
    suspend fun deleteByStates(states: Set<String>): Int {
        val removed = libraryMutex.withLock {
            val current = library
            val result = withContext(Dispatchers.Default) { ChannelExpiry.tombstone(current, states) }
            if (result.removed > 0) {
                withContext(Dispatchers.IO) { libraryStore.save(result.library) }
                library = result.library
            }
            result.removed
        }
        if (removed > 0) scheduleAutoSync()
        return removed
    }

    private suspend fun updateLibrary(transform: (Library) -> Library): Library {
        val next = libraryMutex.withLock {
            val current = library
            val computed = withContext(Dispatchers.Default) { transform(current) }
            if (computed !== current) {
                withContext(Dispatchers.IO) { libraryStore.save(computed) }
                library = computed
            }
            computed
        }
        scheduleAutoSync()
        return next
    }

    /** Full library as an export envelope, tombstones included. */
    fun exportLibraryJson(): String = NooksteadJson.exportJson(
        library,
        DeviceInfo(name = deviceName, app = "Nookstead Player", version = APP_VERSION),
        includeTombstones = true
    ).toString(2)

    /** Merge an exported file into this device's library (file transport). */
    suspend fun importLibrary(text: String): MergeStats {
        val incoming = withContext(Dispatchers.IO) { NooksteadJson.parseLibrary(text) }
        val result = libraryMutex.withLock {
            val current = library
            val merged = withContext(Dispatchers.Default) { MergeEngine.mergeLibraries(current, incoming) }
            withContext(Dispatchers.IO) { libraryStore.save(merged.library) }
            library = merged.library
            merged
        }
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
        val url = extractSharedUrl(text).trim()
        require(url.isNotBlank()) { "No stream link found" }
        // Classify so HLS/DASH links get the right MediaSource instead of
        // being treated as progressive files.
        val type = com.vtuli8709.nookstead.mobile.browser.StreamDetector.classify(url, "")
        val title = url.substringAfterLast('/').substringBefore('?').ifBlank { "Shared stream" }
        return upsertSharedChannel(url = url, title = title, referer = "", origin = "", type = type)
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
        val cleanOrigin = if (page.isNotEmpty()) {
            com.vtuli8709.nookstead.mobile.browser.StreamDetector.originOf(page)
        } else {
            com.vtuli8709.nookstead.mobile.browser.StreamDetector.originOf(cleanUrl)
        }
        val cleanTitle = title.trim().take(160).ifEmpty {
            com.vtuli8709.nookstead.mobile.browser.StreamDetector.defaultTitleFor(cleanUrl, cleanType)
        }
        val nowMs = System.currentTimeMillis()
        val now = Schema.formatMillis(nowMs)
        val channel = Channel(
            id = Schema.newId(),
            url = cleanUrl,
            title = cleanTitle,
            channelName = cleanTitle,
            pageTitle = cleanTitle,
            pageUrl = page,
            type = cleanType,
            referer = page,
            origin = cleanOrigin,
            source = source,
            savedAt = now,
            updatedAt = now
        )
        // HLS/DASH pages hand out a fresh signed URL for the same manifest on
        // every visit. Reuse the existing channel (keeping its id, title and
        // category) instead of adding a duplicate each time the link renews.
        var matchedId: String? = null
        val next = updateLibrary { lib ->
            val match = lib.channels.firstOrNull { existing ->
                if (existing.deletedAt != null) return@firstOrNull false
                val same = com.vtuli8709.nookstead.mobile.browser.StreamDetector.sameStream(
                    existing.url, existing.type, cleanUrl, cleanType
                )
                if (same) return@firstOrNull true
                // The same channel can be served from a mirror host (mz01/mz02)
                // at the same manifest path. Treat it as the same channel when
                // the source page or the title matches too.
                (existing.type.trim().uppercase() == cleanType) &&
                    (cleanType == "HLS" || cleanType == "DASH") &&
                    com.vtuli8709.nookstead.mobile.browser.StreamDetector.sameManifestPath(
                        existing.url, cleanUrl
                    ) && (
                        (page.isNotEmpty() && existing.pageUrl.trim() == page) ||
                            existing.title.trim().equals(cleanTitle, ignoreCase = true)
                        )
            }
            if (match != null) {
                matchedId = match.id
                MergeEngine.updateStreamLink(
                    lib,
                    match.id,
                    cleanUrl,
                    pageUrl = page,
                    referer = page,
                    origin = cleanOrigin,
                    nowMillis = nowMs
                )
            } else {
                MergeEngine.upsert(lib, channel, nowMs)
            }
        }
        return matchedId?.let { id -> next.channels.firstOrNull { it.id == id } }
            ?: next.channels.firstOrNull {
                Schema.normalizeUrl(it.url) == Schema.normalizeUrl(cleanUrl)
            }
            ?: channel
    }

    /**
     * Stores a freshly resolved signed stream URL on an existing channel,
     * keeping its id and user edits so sync updates the same record elsewhere.
     * Returns the updated channel, or null when it is gone or not refreshable.
     */
    suspend fun refreshChannelLink(identity: String, newUrl: String): Channel? {
        var targetId: String? = null
        val next = updateLibrary { lib ->
            val current = lib.channels.firstOrNull {
                it.id == identity || Schema.normalizeUrl(it.url) == Schema.normalizeUrl(identity)
            } ?: return@updateLibrary lib
            if (current.deletedAt != null || current.pageUrl.isBlank()) return@updateLibrary lib
            targetId = current.id
            MergeEngine.updateStreamLink(lib, current.id, newUrl)
        }
        return targetId?.let { id -> next.channels.firstOrNull { it.id == id } }
    }

    private fun extractSharedUrl(text: String): String =
        com.vtuli8709.nookstead.mobile.browser.StreamDetector.extractShareUrl(text).orEmpty()

    fun addCapturedStreams(items: List<org.json.JSONObject>): Int {
        val channels = items.mapNotNull { NooksteadJson.channelFromCapture(it) }
        if (channels.isEmpty()) return 0
        scope.launch {
            updateLibrary { lib -> MergeEngine.upsertMany(lib, channels) }
        }
        return channels.size
    }

    /**
     * Drops every connection (desktop pairing and cloud sign-in) but keeps
     * the library on this device.
     */
    fun resetConnection() {
        // Invalidate and cancel any in-flight or scheduled automatic sync so it
        // cannot resurrect the old pairing or overwrite the library afterwards.
        connectionGeneration.incrementAndGet()
        autoSyncJob?.cancel()
        autoSyncJob = null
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
        connectionGeneration.incrementAndGet()
        autoSyncJob?.cancel()
        autoSyncJob = null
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
        connectionGeneration.incrementAndGet()
        autoSyncJob?.cancel()
        autoSyncJob = null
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
        val generation = connectionGeneration.get()
        if (session.isExpired()) {
            val refreshed = withContext(Dispatchers.IO) { cloudClient.refresh(config, session) }
            if (generation != connectionGeneration.get()) return null
            session = refreshed
            withContext(Dispatchers.IO) { cloudStore.saveSession(session) }
            cloudSession = session
        }
        val local = library
        val result = try {
            withContext(Dispatchers.IO) { cloudEngine.sync(config, session, local, deviceName) }
        } catch (e: CloudException) {
            if (e.status != 401) throw e
            val refreshed = withContext(Dispatchers.IO) { cloudClient.refresh(config, session) }
            if (generation != connectionGeneration.get()) return null
            session = refreshed
            withContext(Dispatchers.IO) { cloudStore.saveSession(session) }
            cloudSession = session
            withContext(Dispatchers.IO) { cloudEngine.sync(config, session, local, deviceName) }
        }
        if (generation != connectionGeneration.get()) return null
        val stats = libraryMutex.withLock {
            // Same as the LAN path: fold the finished round trip into the
            // library as it stands now instead of replacing it, so edits,
            // adds and deletes made during the request are not undone.
            val current = library
            val synced = withContext(Dispatchers.Default) {
                preserveLocalHealth(reconcileSyncResult(current, result.library), current)
            }
            if (generation == connectionGeneration.get()) {
                withContext(Dispatchers.IO) { libraryStore.save(synced) }
                library = synced
            }
            result.stats
        }
        if (generation != connectionGeneration.get()) return null
        lastSyncedAt = Schema.nowIso()
        prefs.edit().putString(KEY_LAST_SYNC, lastSyncedAt).apply()
        return stats
    }

    private companion object {
        const val KEY_DEVICE_NAME = "deviceName"
        const val KEY_LAST_SYNC = "lastSyncedAt"
        const val KEY_LAST_HOST = "lastHost"
    }
}
