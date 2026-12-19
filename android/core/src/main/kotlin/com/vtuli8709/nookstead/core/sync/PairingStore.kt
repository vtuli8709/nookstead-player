package com.vtuli8709.nookstead.core.sync

data class PairedDesktop(
    val baseUrl: String = "",
    val token: String = "",
    val deviceId: String = "",
    val desktopName: String = "",
    val pairedAt: String = ""
)

/**
 * Where a paired desktop's bearer token lives. The Android implementation uses
 * app-private SharedPreferences; the token never leaves the device.
 */
interface PairingStore {
    fun load(): PairedDesktop?
    fun save(value: PairedDesktop)
    fun clear()
}
