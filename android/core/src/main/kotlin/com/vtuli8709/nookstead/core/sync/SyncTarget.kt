package com.vtuli8709.nookstead.core.sync

import java.net.URI

/**
 * Normalizes what a user types on a TV remote into the base URL the desktop
 * LAN server expects. The server requires a Host header that is an IP literal,
 * so hostnames are rejected here too (except `localhost`, which the server
 * accepts for same-machine testing).
 */
object SyncTarget {
    const val DEFAULT_PORT = 47616

    fun normalize(raw: String?): String? {
        val input = raw?.trim().orEmpty()
        if (input.isEmpty()) return null

        val withScheme = when {
            input.startsWith("http://", ignoreCase = true) -> input
            // A scheme other than http would either fail TLS or bypass the
            // LAN-only assumption; refuse it instead of silently rewriting.
            input.contains("://") -> return null
            else -> "http://$input"
        }

        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return null
        }

        if (!uri.scheme.equals("http", ignoreCase = true)) return null
        if (uri.rawUserInfo != null) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null

        val path = uri.rawPath.orEmpty()
        if (path.isNotEmpty() && path != "/") return null

        val host = uri.host ?: return null
        val bareHost = host.removePrefix("[").removeSuffix("]")
        if (!isAllowedHost(bareHost)) return null

        val port = if (uri.port == -1) DEFAULT_PORT else uri.port
        if (port !in 1..65535) return null

        val hostForUrl = if (bareHost.contains(':')) "[$bareHost]" else bareHost
        return "http://$hostForUrl:$port"
    }

    /** `192.168.1.20:47616`, for display only. */
    fun display(baseUrl: String?): String =
        baseUrl.orEmpty()
            .removePrefix("http://")
            .removeSuffix("/")

    fun isAllowedHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 255) return false
        if (host.equals("localhost", ignoreCase = true)) return true

        if (host.contains(':')) {
            // IPv6 literal without brackets. Be strict about the character set.
            return host.count { it == ':' } >= 2 &&
                host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' }
        }

        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() &&
                part.length <= 3 &&
                part.all(Char::isDigit) &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }
}
