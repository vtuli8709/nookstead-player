package com.vtuli8709.nookstead.core.health

/**
 * Detects signed stream links that carry an expiry timestamp in the query
 * string (for example `.../live.m3u8?md5=...&expires=1798511711`).
 *
 * Many IPTV/CDN players hand out short-lived signed URLs. Once the token
 * expires the saved URL returns HTTP 403 even though the channel itself is
 * fine. Knowing this ahead of a health check lets the UI keep the channel
 * visible and refresh the link from its source page instead of marking the
 * channel as broken or restricted.
 */
object StreamUrlExpiry {
    // Numeric epoch seconds (10 digits) or milliseconds (13 digits). Deliberately
    // ignore duration parameters such as AWS `X-Amz-Expires`.
    private val EXPIRY_PARAM = Regex(
        "[?&](?:expires?|exp)=([0-9]{9,13})(?:[&#]|$)",
        RegexOption.IGNORE_CASE
    )

    /** Expiry time in Unix milliseconds, or null when the URL has no expiry. */
    fun expiresAtMillis(url: String): Long? {
        val raw = EXPIRY_PARAM.find(url.trim())?.groupValues?.get(1) ?: return null
        val value = raw.toLongOrNull() ?: return null
        // Values above 1e11 are milliseconds; smaller values are epoch seconds.
        return if (value > 100_000_000_000L) value else value * 1000L
    }

    /** True when the URL has an expiry timestamp at or before [nowMillis] + [leewayMillis]. */
    fun isExpired(url: String, nowMillis: Long, leewayMillis: Long = 0L): Boolean {
        val expiresAt = expiresAtMillis(url) ?: return false
        return expiresAt <= nowMillis + leewayMillis
    }
}
