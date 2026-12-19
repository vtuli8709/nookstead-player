package com.vtuli8709.nookstead.core.storage

import android.content.Context
import android.os.Build
import android.util.Log
import com.vtuli8709.nookstead.core.cloud.CloudConfig
import com.vtuli8709.nookstead.core.cloud.CloudSession
import com.vtuli8709.nookstead.core.cloud.CloudStore
import com.vtuli8709.nookstead.core.json.NooksteadJson
import com.vtuli8709.nookstead.core.model.Library
import com.vtuli8709.nookstead.core.sync.PairedDesktop
import com.vtuli8709.nookstead.core.sync.PairingStore
import java.io.File

/**
 * App-private storage for the paired-desktop bearer token.
 *
 * The token is a 256-bit secret issued once by the desktop. SharedPreferences
 * keeps it out of reach of other apps (app sandbox) but not off a rooted
 * device; hardware-backed encryption is a later hardening step.
 */
class SharedPreferencesPairingStore(
    context: Context,
    prefsName: String = "nookstead-connection"
) : PairingStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun load(): PairedDesktop? {
        val baseUrl = prefs.getString(KEY_BASE_URL, null) ?: return null
        val token = prefs.getString(KEY_TOKEN, null) ?: return null
        if (baseUrl.isEmpty() || token.isEmpty()) return null
        return PairedDesktop(
            baseUrl = baseUrl,
            token = token,
            deviceId = prefs.getString(KEY_DEVICE_ID, "").orEmpty(),
            desktopName = prefs.getString(KEY_DESKTOP_NAME, "").orEmpty(),
            pairedAt = prefs.getString(KEY_PAIRED_AT, "").orEmpty()
        )
    }

    override fun save(value: PairedDesktop) {
        prefs.edit()
            .putString(KEY_BASE_URL, value.baseUrl)
            .putString(KEY_TOKEN, value.token)
            .putString(KEY_DEVICE_ID, value.deviceId)
            .putString(KEY_DESKTOP_NAME, value.desktopName)
            .putString(KEY_PAIRED_AT, value.pairedAt)
            .apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_BASE_URL = "baseUrl"
        const val KEY_TOKEN = "token"
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_DESKTOP_NAME = "desktopName"
        const val KEY_PAIRED_AT = "pairedAt"
    }
}

/**
 * App-private storage for the optional cloud (Supabase) configuration and the
 * signed-in session. Only the refresh token is kept, never the password.
 */
class SharedPreferencesCloudStore(
    context: Context,
    prefsName: String = "nookstead-cloud"
) : CloudStore {
    private val prefs = context.applicationContext
        .getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun loadConfig(): CloudConfig = CloudConfig(
        baseUrl = prefs.getString(KEY_BASE_URL, "").orEmpty(),
        anonKey = prefs.getString(KEY_ANON_KEY, "").orEmpty()
    )

    override fun saveConfig(config: CloudConfig) {
        prefs.edit()
            .putString(KEY_BASE_URL, config.baseUrl)
            .putString(KEY_ANON_KEY, config.anonKey)
            .apply()
    }

    override fun loadSession(): CloudSession? {
        val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, "").orEmpty()
        if (refreshToken.isEmpty()) return null
        return CloudSession(
            accessToken = prefs.getString(KEY_ACCESS_TOKEN, "").orEmpty(),
            refreshToken = refreshToken,
            userId = prefs.getString(KEY_USER_ID, "").orEmpty(),
            email = prefs.getString(KEY_EMAIL, "").orEmpty(),
            expiresAtMillis = prefs.getLong(KEY_EXPIRES_AT, 0L)
        )
    }

    override fun saveSession(session: CloudSession) {
        prefs.edit()
            .putString(KEY_ACCESS_TOKEN, session.accessToken)
            .putString(KEY_REFRESH_TOKEN, session.refreshToken)
            .putString(KEY_USER_ID, session.userId)
            .putString(KEY_EMAIL, session.email)
            .putLong(KEY_EXPIRES_AT, session.expiresAtMillis)
            .apply()
    }

    override fun clearSession() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_USER_ID)
            .remove(KEY_EMAIL)
            .remove(KEY_EXPIRES_AT)
            .apply()
    }

    private companion object {
        const val KEY_BASE_URL = "baseUrl"
        const val KEY_ANON_KEY = "anonKey"
        const val KEY_ACCESS_TOKEN = "accessToken"
        const val KEY_REFRESH_TOKEN = "refreshToken"
        const val KEY_USER_ID = "userId"
        const val KEY_EMAIL = "email"
        const val KEY_EXPIRES_AT = "expiresAt"
    }
}

/**
 * Stores the library as the same `{schemaVersion, savedAt, streams}` envelope
 * the desktop writes, so a file can move between platforms unchanged.
 */class FileLibraryStore(
    context: Context,
    fileName: String = "library.json"
) : LibraryStore {
    private val directory = context.applicationContext.filesDir
    private val file = File(directory, fileName)

    override fun load(): Library {
        if (!file.isFile) return Library.empty()
        return try {
            NooksteadJson.parseLibrary(file.readText(Charsets.UTF_8))
        } catch (e: Exception) {
            Log.w(TAG, "Could not read ${file.name}; quarantining it", e)
            quarantine()
            Library.empty()
        }
    }

    override fun save(library: Library) {
        val payload = NooksteadJson.toDiskJson(library).toString()
        val temp = File(directory, "${file.name}.tmp")
        temp.writeText(payload, Charsets.UTF_8)
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Could not replace ${file.name}; writing in place")
            file.writeText(payload, Charsets.UTF_8)
            temp.delete()
            return
        }
        if (!temp.renameTo(file)) {
            file.writeText(payload, Charsets.UTF_8)
            temp.delete()
        }
    }

    private fun quarantine() {
        try {
            file.renameTo(File(directory, "${file.name}.corrupt-${System.currentTimeMillis()}"))
        } catch (e: Exception) {
            Log.w(TAG, "Could not quarantine ${file.name}", e)
        }
    }

    private companion object {
        const val TAG = "NooksteadLibrary"
    }
}

object DeviceNames {
    /** Fire TV and phone model name, cleaned the same way the desktop cleans it. */
    fun defaultName(): String {
        val model = try {
            Build.MODEL
        } catch (_: Throwable) {
            null
        }
        return clean(model, "Android")
    }

    fun clean(value: String?, fallback: String = "Android"): String {
        val cleaned = value.orEmpty()
            .filter { it.code >= 0x20 && it.code != 0x7f }
            .trim()
            .take(60)
        return cleaned.ifEmpty { fallback }
    }
}
