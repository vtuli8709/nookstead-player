package com.vtuli8709.nookstead.tv

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.cloud.CloudConfig
import com.vtuli8709.nookstead.core.cloud.CloudException
import com.vtuli8709.nookstead.core.cloud.CloudSession
import com.vtuli8709.nookstead.core.cloud.CloudSyncClient
import com.vtuli8709.nookstead.core.cloud.CloudSyncEngine
import com.vtuli8709.nookstead.core.expiry.ChannelExpiry
import com.vtuli8709.nookstead.core.health.StreamHealthChecker
import com.vtuli8709.nookstead.core.json.NooksteadJson
import com.vtuli8709.nookstead.core.model.DeviceInfo
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.Library
import com.vtuli8709.nookstead.core.model.MergeStats
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.sync.PairingCode
import com.vtuli8709.nookstead.core.sync.PairedDesktop
import com.vtuli8709.nookstead.core.sync.SyncClient
import com.vtuli8709.nookstead.core.sync.SyncTarget
import com.vtuli8709.nookstead.core.sync.SyncException
import com.vtuli8709.nookstead.core.storage.DeviceNames
import com.vtuli8709.nookstead.core.storage.FileLibraryStore
import com.vtuli8709.nookstead.core.storage.SharedPreferencesCloudStore
import com.vtuli8709.nookstead.core.storage.SharedPreferencesPairingStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

const val APP_VERSION = "0.1.0"

/** Holds app state shared by the composables; a plain class is enough for a TV app. */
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
            client.pair(base, cleanCode, deviceName, "android-tv")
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
    suspend fun syncNow(): MergeStats? {
        val connection = pairing
        if (connection == null) {
            if (cloudSession != null) return syncCloud()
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
        val merged = MergeEngine.mergeLibraries(local, result.library).library
        withContext(Dispatchers.IO) {
            libraryStore.save(merged)
        }
        library = merged
        lastSyncedAt = Schema.nowIso()
        prefs.edit().putString(KEY_LAST_SYNC, lastSyncedAt).apply()
        return result.stats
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
    suspend fun deleteExpired(): Int {
        val expired = library.channels.filter {
            it.deletedAt == null && it.health?.state == StreamHealthChecker.STATE_DOWN
        }
        if (expired.isEmpty()) return 0
        var next = library
        for (channel in expired) next = MergeEngine.remove(next, channel.id)
        withContext(Dispatchers.IO) {
            libraryStore.save(next)
        }
        library = next
        return expired.size
    }

    private suspend fun updateLibrary(transform: (Library) -> Library) {
        val next = transform(library)
        withContext(Dispatchers.IO) {
            libraryStore.save(next)
        }
        library = next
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
        return result.stats
    }

    suspend fun forget() {
        pairingStore.clear()
        withContext(Dispatchers.IO) {
            libraryStore.save(Library.empty())
        }
        pairing = null
        lastSyncedAt = ""
        prefs.edit().remove(KEY_LAST_SYNC).apply()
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
    suspend fun syncCloud(): MergeStats? {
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
        withContext(Dispatchers.IO) {
            libraryStore.save(result.library)
        }
        library = result.library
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
