package com.vtuli8709.nookstead.core.sync

import java.net.URLDecoder
import java.net.URLEncoder

/** What a pairing QR carries: where the desktop is and the current code. */
data class PairQrPayload(
    val host: String,
    val port: Int,
    val code: String
) {
    /** The text to put in the pair screen's address field. */
    val hostInput: String
        get() {
            val bare = host.removePrefix("[").removeSuffix("]")
            val shown = if (bare.contains(':')) "[$bare]" else bare
            return if (port in 1..65535) "$shown:$port" else shown
        }
}

/**
 * The pairing QR format shared by the desktop (which draws it) and the phone
 * (which scans it):
 *
 *     nookstead://pair?host=192.168.1.20&port=47616&code=482913
 *
 * Parsing is done by hand so it also runs in JVM unit tests.
 */
object PairQr {
    const val SCHEME = "nookstead://pair"

    fun encode(host: String, port: Int, code: String): String {
        val safeHost = URLEncoder.encode(host.trim(), "UTF-8")
        return "$SCHEME?host=$safeHost&port=$port&code=${code.trim()}"
    }

    fun decode(text: String): PairQrPayload? {
        val trimmed = text.trim()
        if (!trimmed.regionMatches(0, SCHEME, 0, SCHEME.length, ignoreCase = true)) return null
        val rest = trimmed.substring(SCHEME.length)
        if (!rest.startsWith("?")) return null

        val params = HashMap<String, String>()
        for (part in rest.substring(1).split("&")) {
            val index = part.indexOf('=')
            if (index <= 0) continue
            val key = part.substring(0, index)
            val value = try {
                URLDecoder.decode(part.substring(index + 1), "UTF-8")
            } catch (_: Exception) {
                part.substring(index + 1)
            }
            params[key] = value
        }

        val host = params["host"]?.trim().orEmpty()
        if (host.isEmpty()) return null
        val port = params["port"]?.toIntOrNull() ?: 0
        val code = params["code"]?.trim().orEmpty()
        if (!PairingCode.isWellFormed(code)) return null
        return PairQrPayload(host = host, port = port, code = code)
    }
}
