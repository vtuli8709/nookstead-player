package com.vtuli8709.nookstead.core

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.TimeZone

/**
 * Schema constants and normalization shared with the desktop app's
 * `src/schema.js`. Every rule here must stay identical to the desktop side;
 * the merge engine depends on it.
 */
object Schema {
    const val VERSION = 1
    const val MAX_CHANNELS = 500
    const val TOMBSTONE_DAYS = 30
    const val TOMBSTONE_MS = TOMBSTONE_DAYS * 24L * 60L * 60L * 1000L

    const val DEFAULT_CATEGORY = "General"

    val CATEGORIES = listOf(
        "All", "Entertainment", "Financial", "General", "Kids", "Local", "Movies",
        "Music", "News", "Religious", "Specialized", "Sport", "Tele Shopping", "Weather"
    )
    val ASSIGNABLE_CATEGORIES: List<String> = CATEGORIES.filter { it != "All" }

    private val RANDOM = Random()
    private const val ALPHABET = "0123456789abcdefghijklmnopqrstuvwxyz"

    private const val OUT_PATTERN = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"
    private val ISO_RE = Regex(
        "^([0-9]{4})-([0-9]{2})-([0-9]{2})" +
            "(?:[T ]([0-9]{2}):([0-9]{2})(?::([0-9]{2})(?:\\.([0-9]{1,9}))?)?" +
            "(Z|[+-][0-9]{2}:?[0-9]{2})?)?$"
    )

    fun normCategory(category: String?): String =
        if (category != null && ASSIGNABLE_CATEGORIES.contains(category)) category else DEFAULT_CATEGORY

    /** Mirrors the desktop `str(v, n)` helper: null-safe, truncated. */
    fun str(value: String?, max: Int = 2000): String =
        (value ?: "").take(max)

    fun nowIso(): String = formatMillis(System.currentTimeMillis())

    /** JS `new Date(ms).toISOString()`: always UTC, always 3 fractional digits. */
    fun formatMillis(millis: Long): String {
        val format = SimpleDateFormat(OUT_PATTERN, Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(millis))
    }

    /**
     * Parse the date shapes the desktop can write. Returns epoch millis, or
     * null when unparseable (matching `Date.parse` returning NaN).
     *
     * Timestamps without a zone are treated as UTC: the desktop always writes
     * `toISOString()`, so this only affects hand-edited files, and UTC keeps
     * two devices from disagreeing about a merge.
     */
    fun parseMillis(value: String?): Long? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val match = ISO_RE.matchEntire(raw) ?: return null
        val g = match.groupValues
        val year = g[1].toInt()
        val month = g[2].toInt()
        val day = g[3].toInt()
        val hour = if (g[4].isEmpty()) 0 else g[4].toInt()
        val minute = if (g[5].isEmpty()) 0 else g[5].toInt()
        val second = if (g[6].isEmpty()) 0 else g[6].toInt()
        val millis = if (g[7].isEmpty()) 0 else g[7].take(3).padEnd(3, '0').toInt()
        if (month !in 1..12 || day !in 1..31) return null
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null

        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US)
        calendar.isLenient = false
        calendar.clear()
        calendar.set(year, month - 1, day, hour, minute, second)
        calendar.set(Calendar.MILLISECOND, millis)
        val utc = try { calendar.timeInMillis } catch (_: IllegalArgumentException) { return null }

        val zone = g[8]
        if (zone.isEmpty() || zone == "Z") return utc
        val sign = if (zone[0] == '-') -1 else 1
        val digits = zone.substring(1).replace(":", "")
        if (digits.length != 4) return null
        val offsetMinutes = sign * (digits.substring(0, 2).toInt() * 60 + digits.substring(2).toInt())
        return utc - offsetMinutes * 60_000L
    }

    /** Accept any parseable date and emit an ISO string, else [fallback]. */
    fun isoOr(value: String?, fallback: String?): String? {
        val millis = parseMillis(value)
        return if (millis != null) formatMillis(millis) else fallback
    }

    /** Local `HH:mm` for an ISO timestamp, or "" when it cannot be parsed. */
    fun formatLocalTime(iso: String?, timeZone: TimeZone = TimeZone.getDefault()): String {
        val millis = parseMillis(iso) ?: return ""
        val format = SimpleDateFormat("HH:mm", Locale.getDefault())
        format.timeZone = timeZone
        return format.format(Date(millis))
    }

    fun newId(prefix: String = "ch"): String {
        val time = System.currentTimeMillis().toString(36)
        val suffix = buildString(6) {
            repeat(6) { append(ALPHABET[RANDOM.nextInt(ALPHABET.length)]) }
        }
        return "$prefix-$time-$suffix"
    }

    /**
     * Scheme/host lowercased, default port and fragment dropped, path + query
     * kept. Same output as the desktop `normalizeUrl`.
     */
    fun normalizeUrl(raw: String?): String {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return ""
        return try {
            val uri = java.net.URI(s)
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return s
            if (scheme != "http" && scheme != "https") return s
            val host = uri.host ?: return s
            val builder = StringBuilder()
            builder.append(scheme).append("://").append(host.lowercase(Locale.US))
            val port = uri.port
            val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            if (port != -1 && !defaultPort) builder.append(':').append(port)
            val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
            builder.append(path)
            uri.rawQuery?.let { builder.append('?').append(it) }
            builder.toString()
        } catch (_: Exception) {
            s
        }
    }
}
