package com.vtuli8709.nookstead.core.cloud

/**
 * Where the cloud configuration and the signed-in session live. The Android
 * implementation uses app-private SharedPreferences; the password is never
 * stored, only the refresh token issued by the auth service.
 */
interface CloudStore {
    fun loadConfig(): CloudConfig
    fun saveConfig(config: CloudConfig)
    fun loadSession(): CloudSession?
    fun saveSession(session: CloudSession)
    fun clearSession()
}
