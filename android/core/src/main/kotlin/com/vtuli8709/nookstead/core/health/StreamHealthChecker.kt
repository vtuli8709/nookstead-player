package com.vtuli8709.nookstead.core.health

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.Health
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight, blocking reachability check for a channel URL, mirroring the
 * desktop health checker's intent: short timeouts, the channel's playback
 * headers, and an advisory result only. Health is device-local and is never
 * merged across devices.
 */
class StreamHealthChecker(
    private val connectTimeoutMs: Int = 4_000,
    private val readTimeoutMs: Int = 6_000,
    private val userAgent: String = "Nookstead-Player-Android/0.1"
) {
    fun check(channel: Channel): Health {
        val checkedAt = Schema.nowIso()
        val url = channel.url.trim()
        if (url.isEmpty()) {
            return Health(state = STATE_DOWN, checkedAt = checkedAt, httpStatus = 0, reason = "no URL")
        }
        // A signed link that has already expired will answer 403 even though the
        // stream is fine. Playback refreshes it from `pageUrl`; do not turn that
        // into a permanent "restricted" result that hides the channel.
        if (channel.pageUrl.isNotBlank() && StreamUrlExpiry.isExpired(url, System.currentTimeMillis())) {
            return Health(
                state = STATE_UNKNOWN,
                checkedAt = checkedAt,
                httpStatus = 0,
                kind = "",
                reason = "link expired; plays with a fresh link"
            )
        }
        return try {
            val status = probe(url, channel)
            val state = when {
                status in 200..399 -> STATE_LIVE
                // The stream exists but refuses us: a session or referer
                // might fix it, so it is restricted rather than expired.
                status == 401 || status == 403 -> STATE_RESTRICTED
                else -> STATE_DOWN
            }
            Health(
                state = state,
                checkedAt = checkedAt,
                httpStatus = status,
                kind = "",
                reason = when (state) {
                    STATE_LIVE -> "reachable"
                    STATE_RESTRICTED -> "needs session/referer (HTTP $status)"
                    else -> "HTTP $status"
                }
            )
        } catch (e: Exception) {
            Health(
                state = STATE_DOWN,
                checkedAt = checkedAt,
                httpStatus = 0,
                kind = "",
                reason = e.message ?: "unreachable"
            )
        }
    }

    private fun probe(url: String, channel: Channel): Int {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            // A byte range is enough to see whether the stream answers.
            connection.setRequestProperty("Range", "bytes=0-0")
            connection.setRequestProperty("User-Agent", userAgent)
            if (channel.referer.isNotEmpty()) {
                connection.setRequestProperty("Referer", channel.referer)
            }
            if (channel.origin.isNotEmpty()) {
                connection.setRequestProperty("Origin", channel.origin)
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            stream?.let {
                it.read(ByteArray(1024))
                it.close()
            }
            return status
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val STATE_LIVE = "live"
        // Matches the desktop schema's health states (Health.STATES).
        const val STATE_DOWN = "down"
        const val STATE_RESTRICTED = "restricted"
        const val STATE_UNKNOWN = "unknown"
    }
}
