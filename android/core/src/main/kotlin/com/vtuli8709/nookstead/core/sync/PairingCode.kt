package com.vtuli8709.nookstead.core.sync

/**
 * Pairing-code rules shared by the device UI and the sync client. The desktop
 * server accepts exactly six digits and compares in constant time; this mirrors
 * the shape check before any request is sent.
 */
object PairingCode {
    private val FORMAT = Regex("^\\d{6}$")

    fun isWellFormed(code: String?): Boolean = code != null && FORMAT.matches(code)

    fun matches(input: String?, expected: String?): Boolean {
        val given = input ?: return false
        val actual = expected ?: return false
        if (!FORMAT.matches(given) || !FORMAT.matches(actual)) return false
        var difference = 0
        for (index in 0 until 6) {
            difference = difference or (given[index].code xor actual[index].code)
        }
        return difference == 0
    }
}
