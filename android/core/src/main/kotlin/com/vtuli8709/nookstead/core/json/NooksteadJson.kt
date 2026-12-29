package com.vtuli8709.nookstead.core.json

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.merge.MergeEngine
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.DeviceInfo
import com.vtuli8709.nookstead.core.model.Health
import com.vtuli8709.nookstead.core.model.Library
import com.vtuli8709.nookstead.core.model.MergeStats
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * JSON shapes shared with the desktop app. Field names, omission rules and
 * envelopes mirror `src/schema.js` exactly:
 *
 *  - disk:   `{schemaVersion, savedAt, streams:[...]}`
 *  - export: `{schemaVersion, exportedAt, device, categories, channels:[...]}`
 *  - inputs: a bare array, `{channels:[...]}` or `{streams:[...]}` all parse.
 *
 * This code runs on Android, where `org.json` is part of the platform. Unit
 * tests substitute the reference `org.json` implementation.
 */
object NooksteadJson {

    fun text(json: JSONObject, key: String): String =
        if (!json.has(key) || json.isNull(key)) "" else json.optString(key, "")

    fun healthToJson(health: Health): JSONObject = JSONObject().apply {
        put("state", health.state)
        put("checkedAt", health.checkedAt)
        put("httpStatus", health.httpStatus)
        put("kind", health.kind)
        put("reason", health.reason)
        if (health.expiredSince.isNotEmpty()) put("expiredSince", health.expiredSince)
    }

    fun healthFromJson(json: JSONObject): Health = Health(
        state = text(json, "state"),
        checkedAt = text(json, "checkedAt"),
        httpStatus = json.optInt("httpStatus", 0),
        kind = text(json, "kind"),
        reason = text(json, "reason"),
        expiredSince = text(json, "expiredSince")
    )

    fun channelToJson(channel: Channel, includeHealth: Boolean = true): JSONObject = JSONObject().apply {
        put("id", channel.id)
        put("url", channel.url)
        put("type", channel.type)
        put("title", channel.title)
        put("channelName", channel.channelName)
        put("pageTitle", channel.pageTitle)
        put("pageUrl", channel.pageUrl)
        put("origin", channel.origin)
        put("referer", channel.referer)
        put("source", channel.source)
        put("category", channel.category)
        put("savedAt", channel.savedAt)
        put("updatedAt", channel.updatedAt)
        // The desktop writes deletedAt explicitly, including null.
        put("deletedAt", channel.deletedAt ?: JSONObject.NULL)
        // False flags are omitted, exactly like the desktop sanitizer.
        if (channel.customTitle) put("customTitle", true)
        if (channel.customCategory) put("customCategory", true)
        // Health is device-local. It stays on disk, but sync/export payloads
        // omit it so check results never leave this device.
        if (includeHealth) channel.health?.let { put("health", healthToJson(it)) }
    }

    fun channelFromJson(json: JSONObject): Channel = Channel(
        id = text(json, "id"),
        url = text(json, "url"),
        type = text(json, "type"),
        title = text(json, "title"),
        channelName = text(json, "channelName"),
        pageTitle = text(json, "pageTitle"),
        pageUrl = text(json, "pageUrl"),
        origin = text(json, "origin"),
        referer = text(json, "referer"),
        source = text(json, "source"),
        category = text(json, "category"),
        savedAt = text(json, "savedAt"),
        updatedAt = text(json, "updatedAt"),
        deletedAt = text(json, "deletedAt").ifEmpty { null },
        customTitle = json.optBoolean("customTitle", false),
        customCategory = json.optBoolean("customCategory", false),
        health = json.optJSONObject("health")?.let(::healthFromJson)
    )

    fun channelsToJson(channels: List<Channel>, includeHealth: Boolean = true): JSONArray = JSONArray().apply {
        channels.forEach { put(channelToJson(it, includeHealth)) }
    }

    fun channelsFromJson(array: JSONArray): List<Channel> {
        val out = ArrayList<Channel>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            out.add(channelFromJson(item))
        }
        return out
    }

    /** `{schemaVersion, channels}` — what the sync client pushes. */
    fun libraryPayload(
        library: Library,
        includeTombstones: Boolean = true,
        nowMillis: Long = System.currentTimeMillis()
    ): JSONObject {
        val base = MergeEngine.migrate(library.channels, nowMillis)
        val channels = if (includeTombstones) base.channels else MergeEngine.alive(base.channels)
        return JSONObject().apply {
            put("schemaVersion", Schema.VERSION)
            // LAN/cloud sync payloads must not carry device-local health.
            put("channels", channelsToJson(channels, includeHealth = false))
        }
    }

    /** Desktop-compatible on-disk envelope. */
    fun toDiskJson(
        library: Library,
        nowMillis: Long = System.currentTimeMillis()
    ): JSONObject {
        val base = MergeEngine.migrate(library.channels, nowMillis)
        return JSONObject().apply {
            put("schemaVersion", Schema.VERSION)
            put("savedAt", Schema.formatMillis(nowMillis))
            put("streams", channelsToJson(base.channels))
        }
    }

    fun exportJson(
        library: Library,
        device: DeviceInfo = DeviceInfo(),
        includeTombstones: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): JSONObject {
        val base = MergeEngine.migrate(library.channels, nowMillis)
        val channels = if (includeTombstones) base.channels else MergeEngine.alive(base.channels)
        return JSONObject().apply {
            put("schemaVersion", Schema.VERSION)
            put("exportedAt", Schema.formatMillis(nowMillis))
            put("device", JSONObject().apply {
                put("name", device.name)
                put("app", device.app.ifEmpty { "Nookstead Player" })
                put("version", device.version)
            })
            put("categories", JSONArray().apply {
                Schema.ASSIGNABLE_CATEGORIES.forEach { put(it) }
            })
            // Exported files are shared; keep device-local health out.
            put("channels", channelsToJson(channels, includeHealth = false))
        }
    }

    /** Parse any known envelope. Throws on text that is not JSON at all. */
    fun parseLibrary(text: String, nowMillis: Long = System.currentTimeMillis()): Library {
        val body = text.removePrefix("\uFEFF").trim()
        if (body.isEmpty()) return Library.empty()
        val channels = when (body[0]) {
            '[' -> channelsFromJson(JSONArray(body))
            '{' -> {
                val root = JSONObject(body)
                val array = root.optJSONArray("channels") ?: root.optJSONArray("streams")
                if (array == null) emptyList() else channelsFromJson(array)
            }
            else -> throw JSONException("library is not JSON")
        }
        return MergeEngine.migrate(channels, nowMillis)
    }

    /** Parse an already-decoded library object (`channels` or `streams`). */
    fun parseLibrary(root: JSONObject, nowMillis: Long = System.currentTimeMillis()): Library {
        val array = root.optJSONArray("channels") ?: root.optJSONArray("streams")
        return MergeEngine.migrate(
            if (array == null) emptyList() else channelsFromJson(array),
            nowMillis
        )
    }

    fun statsFromJson(json: JSONObject?): MergeStats {
        if (json == null) return MergeStats(0, 0, 0)
        return MergeStats(
            added = json.optInt("added", 0),
            updated = json.optInt("updated", 0),
            total = json.optInt("total", 0)
        )
    }

    /**
     * A stream captured by the browser extension
     * (`{url, type, channelName, pageTitle, pageUrl, origin, referer, ...}`)
     * as a channel record, or null when there is no URL.
     */
    fun channelFromCapture(json: JSONObject): Channel? {
        val url = text(json, "url").trim()
        if (url.isEmpty()) return null
        val channelName = text(json, "channelName")
        return Channel(
            url = url,
            type = text(json, "type").uppercase(),
            title = channelName.ifEmpty { text(json, "pageTitle") },
            channelName = channelName,
            pageTitle = text(json, "pageTitle"),
            pageUrl = text(json, "pageUrl"),
            origin = text(json, "origin"),
            referer = text(json, "referer"),
            source = "extension"
        )
    }
}
