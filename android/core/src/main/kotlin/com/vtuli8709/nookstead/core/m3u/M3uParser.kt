package com.vtuli8709.nookstead.core.m3u

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.Library
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

data class M3uParseResult(
    val channels: List<Channel>,
    val skipped: Int = 0,
    /** True when the input is an HLS manifest (segments/variants), not a channel list. */
    val isHlsPlaylist: Boolean = false
)

/**
 * Parses M3U / M3U8 channel playlists:
 *
 * ```
 * #EXTM3U
 * #EXTINF:-1 tvg-name="BBC One" group-title="News",BBC One HD
 * #EXTVLCOPT:http-referrer=https://example.com/
 * https://cdn.example.com/bbc.m3u8
 * ```
 *
 * `#EXTINF` display name wins over `tvg-name`; `group-title` wins over a
 * persistent `#EXTGRP`; `http-referrer` becomes the channel referer. IDs are
 * derived from the normalized URL so re-importing the same playlist updates
 * channels instead of duplicating them.
 */
object M3uParser {

    private val ATTRIBUTE_RE = Regex(
        """([A-Za-z0-9_-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')"""
    )

    private data class ExtInf(val title: String, val attributes: Map<String, String>)

    fun parse(
        text: String,
        baseUrl: String? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): M3uParseResult {
        val lines = text.removePrefix("\uFEFF").split(Regex("\\r?\\n"))

        // An HLS media/master manifest is a stream, not a channel list. Importing
        // its segment URLs as channels would be nonsense.
        if (lines.any { it.trimStart().startsWith("#EXT-X-", ignoreCase = true) }) {
            return M3uParseResult(emptyList(), skipped = 0, isHlsPlaylist = true)
        }

        val channels = ArrayList<Channel>()
        val now = Schema.formatMillis(nowMillis)
        var displayTitle = ""
        var tvgName = ""
        var entryGroup = ""
        var referer = ""
        var persistentGroup = ""
        var skipped = 0

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            if (line.startsWith("#")) {
                val upper = line.uppercase(Locale.US)
                when {
                    upper.startsWith("#EXTINF:") -> {
                        val info = parseExtInf(line)
                        displayTitle = info.title
                        tvgName = info.attributes["tvg-name"].orEmpty()
                        entryGroup = info.attributes["group-title"].orEmpty()
                    }
                    upper.startsWith("#EXTGRP:") -> {
                        persistentGroup = line.substringAfter(':').trim()
                    }
                    upper.startsWith("#EXTVLCOPT:") -> {
                        val option = line.substringAfter(':')
                        val key = option.substringBefore('=').trim().lowercase(Locale.US)
                        val value = option.substringAfter('=', "").trim().trim('"', '\'')
                        if (key == "http-referrer" || key == "http-referer") referer = value
                    }
                    // #EXTM3U, #PLAYLIST and anything else: ignored.
                }
                continue
            }

            val url = resolveUrl(line.substringBefore('|').trim(), baseUrl)
            if (url == null) {
                skipped += 1
                displayTitle = ""; tvgName = ""; entryGroup = ""; referer = ""
                continue
            }
            val pipeRef = if (line.contains('|')) refererFromPipeOptions(line.substringAfter('|')) else ""

            val title = displayTitle.ifEmpty { tvgName }
            val channelName = tvgName.ifEmpty { title }
            val finalTitle = title.ifEmpty { channelName }.ifEmpty { fallbackName(url) }
            val group = entryGroup.ifEmpty { persistentGroup }

            channels.add(
                Channel(
                    id = stableId(url),
                    url = url,
                    type = inferType(url),
                    title = finalTitle,
                    channelName = channelName.ifEmpty { finalTitle },
                    category = Schema.normCategory(group),
                    referer = referer.ifEmpty { pipeRef },
                    source = "m3u",
                    savedAt = now,
                    updatedAt = now
                )
            )

            displayTitle = ""; tvgName = ""; entryGroup = ""; referer = ""
        }

        return M3uParseResult(channels, skipped)
    }

    /** Parse and run through the merge/migration rules (dedupes by URL). */
    fun parseToLibrary(
        text: String,
        baseUrl: String? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): Library = MergeEngine.migrate(parse(text, baseUrl, nowMillis).channels, nowMillis)

    private fun parseExtInf(line: String): ExtInf {
        val payload = line.substringAfter(':', "")
        val comma = unquotedCommaIndex(payload)
        val head = if (comma >= 0) payload.substring(0, comma) else payload
        val title = if (comma >= 0) payload.substring(comma + 1).trim() else ""
        val attributes = LinkedHashMap<String, String>()
        for (match in ATTRIBUTE_RE.findAll(head)) {
            val value = if (match.groupValues[2].isNotEmpty()) match.groupValues[2] else match.groupValues[3]
            attributes[match.groupValues[1].lowercase(Locale.US)] = value
        }
        return ExtInf(title, attributes)
    }

    /** First comma that is not inside a quoted attribute value. */
    private fun unquotedCommaIndex(value: String): Int {
        var quote: Char? = null
        for (index in value.indices) {
            val ch = value[index]
            when {
                quote != null -> if (ch == quote) quote = null
                ch == '"' || ch == '\'' -> quote = ch
                ch == ',' -> return index
            }
        }
        return -1
    }

    private fun refererFromPipeOptions(options: String): String {
        for (part in options.split('&', '|')) {
            val key = part.substringBefore('=', "").trim().lowercase(Locale.US)
            if (key == "referer" || key == "referrer" || key == "http-referrer" || key == "http-referer") {
                return part.substringAfter('=', "").trim().trim('"', '\'')
            }
        }
        return ""
    }

    private fun resolveUrl(raw: String, baseUrl: String?): String? {
        val candidate = raw.trim()
        if (candidate.isEmpty()) return null
        val absolute = try {
            if (baseUrl.isNullOrEmpty()) {
                candidate
            } else {
                URI(baseUrl).resolve(candidate).toString()
            }
        } catch (_: Exception) {
            return null
        }
        val scheme = try {
            URI(absolute).scheme?.lowercase(Locale.US)
        } catch (_: Exception) {
            null
        }
        return if (scheme == "http" || scheme == "https") absolute else null
    }

    /** Same classification the desktop capture uses, minus content-type hints. */
    private fun inferType(url: String): String {
        val path = url.substringBefore('#').substringBefore('?').lowercase(Locale.US)
        return when {
            path.endsWith(".m3u8") || path.endsWith(".m3u") -> "HLS"
            path.endsWith(".mpd") -> "DASH"
            else -> "VIDEO"
        }
    }

    /** Stable ID so a re-import merges instead of creating a duplicate. */
    fun stableId(url: String): String {
        val key = Schema.normalizeUrl(url).ifEmpty { url }
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = buildString(digest.size * 2) {
            for (byte in digest) append(String.format(Locale.US, "%02x", byte))
        }
        return "m3u-" + hex.take(16)
    }

    private fun fallbackName(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val last = path.substringAfterLast('/')
        val base = last.substringBeforeLast('.', last)
        val cleaned = base.replace('-', ' ').replace('_', ' ').trim()
        return cleaned.ifEmpty { "Channel" }
    }
}
