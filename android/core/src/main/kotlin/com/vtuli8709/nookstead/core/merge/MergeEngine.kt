package com.vtuli8709.nookstead.core.merge

import com.vtuli8709.nookstead.core.Schema
import com.vtuli8709.nookstead.core.model.Channel
import com.vtuli8709.nookstead.core.model.DeviceInfo
import com.vtuli8709.nookstead.core.model.ExportPayload
import com.vtuli8709.nookstead.core.model.Health
import com.vtuli8709.nookstead.core.model.Library
import com.vtuli8709.nookstead.core.model.MergeResult
import com.vtuli8709.nookstead.core.model.MergeStats
import java.util.Locale

/**
 * The merge contract from `src/schema.js`, ported rule for rule:
 *
 *  1. identity = stable id, else normalized url
 *  2. last-write-wins per record using `updatedAt`
 *  3. deletes are tombstones; a delete wins ties, a strictly newer edit
 *     resurrects, tombstones purge after 30 days
 *  4. `customTitle` / `customCategory` always beat a synced default
 *  5. health is device-local and never adopted from another device
 *  6. 500 live channels cap
 *
 * Any change here must be mirrored on the desktop, and vice versa.
 */
object MergeEngine {

    fun sanitize(raw: Channel, nowMillis: Long = System.currentTimeMillis()): Channel? {
        val url = Schema.str(raw.url, 2000)
        if (url.isEmpty()) return null

        val fallbackNow = Schema.formatMillis(nowMillis)
        val savedAt = Schema.isoOr(raw.savedAt, fallbackNow) ?: fallbackNow
        val updatedAt = Schema.isoOr(raw.updatedAt, savedAt) ?: savedAt
        val deletedAt = if (raw.deletedAt.isNullOrEmpty()) null else Schema.isoOr(raw.deletedAt, null)

        val titleSource = when {
            raw.title.isNotEmpty() -> raw.title
            raw.channelName.isNotEmpty() -> raw.channelName
            else -> raw.pageTitle
        }

        return Channel(
            id = Schema.str(raw.id, 80).ifEmpty { Schema.newId() },
            url = url,
            type = Schema.str(raw.type, 20).uppercase(Locale.US),
            title = Schema.str(titleSource, 500),
            channelName = Schema.str(raw.channelName, 500),
            pageTitle = Schema.str(raw.pageTitle, 500),
            pageUrl = Schema.str(raw.pageUrl),
            origin = Schema.str(raw.origin),
            referer = Schema.str(raw.referer),
            source = Schema.str(raw.source),
            category = Schema.normCategory(raw.category),
            savedAt = savedAt,
            updatedAt = updatedAt,
            deletedAt = deletedAt,
            customTitle = raw.customTitle,
            customCategory = raw.customCategory,
            health = Health.normalize(raw.health)
        )
    }

    fun tsOf(channel: Channel): Long =
        Schema.parseMillis(channel.updatedAt) ?: Schema.parseMillis(channel.savedAt) ?: 0L

    fun earliestIso(a: String, b: String): String {
        val ta = Schema.parseMillis(a)
        val tb = Schema.parseMillis(b)
        return when {
            ta == null -> b
            tb == null -> a
            ta <= tb -> a
            else -> b
        }
    }

    /** Merge two records of the same channel; [local] supplies device health. */
    fun mergeTwo(
        local: Channel,
        incoming: Channel,
        nowMillis: Long = System.currentTimeMillis()
    ): Channel? {
        val l = sanitize(local, nowMillis) ?: return sanitize(incoming, nowMillis)
        val r = sanitize(incoming, nowMillis) ?: return l

        val lt = tsOf(l)
        val rt = tsOf(r)
        val incomingWins = rt >= lt
        val winner = if (incomingWins) r else l
        val loser = if (incomingWins) l else r

        var out = winner.copy(
            // A user's own rename/category is never overwritten by a synced default.
            title = if (loser.customTitle && !winner.customTitle) loser.title else winner.title,
            channelName = if (loser.customTitle && !winner.customTitle) {
                loser.channelName.ifEmpty { winner.channelName }
            } else {
                winner.channelName
            },
            customTitle = winner.customTitle || loser.customTitle,
            category = if (loser.customCategory && !winner.customCategory) loser.category else winner.category,
            customCategory = winner.customCategory || loser.customCategory,
            id = l.id.ifEmpty { r.id },
            savedAt = earliestIso(l.savedAt, r.savedAt)
        )

        val lDel = Schema.parseMillis(l.deletedAt) ?: 0L
        val rDel = Schema.parseMillis(r.deletedAt) ?: 0L
        val del = maxOf(lDel, rDel)
        val latestEdit = maxOf(lt, rt)
        out = out.copy(
            // Ties go to the delete; a strictly newer edit resurrects.
            deletedAt = if (del != 0L && del >= latestEdit) Schema.formatMillis(del) else null,
            updatedAt = Schema.formatMillis(maxOf(latestEdit, del)),
            // Health describes one device at one moment. Never adopt the other's.
            health = l.health
        )
        return out
    }

    fun gcTombstones(channels: List<Channel>, nowMillis: Long): List<Channel> =
        channels.filter { channel ->
            channel.deletedAt.isNullOrEmpty() ||
                nowMillis - (Schema.parseMillis(channel.deletedAt) ?: 0L) < Schema.TOMBSTONE_MS
        }

    /** Newest first, stale tombstones dropped, live channels capped at 500. */
    fun finalize(channels: List<Channel>, nowMillis: Long = System.currentTimeMillis()): List<Channel> {
        val live = gcTombstones(channels, nowMillis).sortedWith(
            compareByDescending<Channel> { tsOf(it) }
                .thenByDescending { Schema.parseMillis(it.savedAt) ?: 0L }
        )
        val alive = live.filter { it.deletedAt.isNullOrEmpty() }.take(Schema.MAX_CHANNELS)
        val dead = live.filter { !it.deletedAt.isNullOrEmpty() }.take(Schema.MAX_CHANNELS)
        return alive + dead
    }

    /** Canonicalize a list; deduplicates by normalized URL. */
    fun migrate(
        channels: List<Channel>,
        nowMillis: Long = System.currentTimeMillis()
    ): Library {
        val byKey = LinkedHashMap<String, Channel>()
        for (raw in channels) {
            val record = sanitize(raw, nowMillis) ?: continue
            val key = Schema.normalizeUrl(record.url)
            val previous = byKey[key]
            byKey[key] = if (previous != null) {
                mergeTwo(previous, record, nowMillis) ?: record
            } else {
                record
            }
        }
        return Library(Schema.VERSION, finalize(byKey.values.toList(), nowMillis))
    }

    /**
     * Merge [incoming] into [local]. Health from the incoming side is dropped:
     * each device re-checks its own streams.
     */
    fun mergeLibraries(
        local: Library,
        incoming: Library,
        nowMillis: Long = System.currentTimeMillis()
    ): MergeResult {
        val localMigrated = migrate(local.channels, nowMillis)
        val incomingMigrated = migrate(incoming.channels, nowMillis)
        val out = localMigrated.channels.toMutableList()
        val byKey = HashMap<String, Channel>()
        val byId = HashMap<String, Channel>()
        for (channel in out) {
            byKey[Schema.normalizeUrl(channel.url)] = channel
            byId[channel.id] = channel
        }

        var added = 0
        var updated = 0
        for (record in incomingMigrated.channels) {
            val clean = record.copy(health = null)
            val hit = (if (clean.id.isNotEmpty()) byId[clean.id] else null)
                ?: byKey[Schema.normalizeUrl(clean.url)]
            if (hit == null) {
                out.add(clean)
                byKey[Schema.normalizeUrl(clean.url)] = clean
                byId[clean.id] = clean
                added += 1
                continue
            }
            val merged = mergeTwo(hit, clean, nowMillis) ?: continue
            val index = out.indexOfFirst { it === hit }
            if (index >= 0) out[index] = merged else out.add(merged)
            byKey[Schema.normalizeUrl(merged.url)] = merged
            byId[merged.id] = merged
            // Only a record that actually changed counts, otherwise every
            // sync reports the whole library as "updated".
            if (merged != hit) updated += 1
        }

        val channels = finalize(out, nowMillis)
        return MergeResult(
            Library(Schema.VERSION, channels),
            MergeStats(added = added, updated = updated, total = channels.count { it.deletedAt.isNullOrEmpty() })
        )
    }

    fun alive(channels: List<Channel>): List<Channel> = channels.filter { it.deletedAt.isNullOrEmpty() }

    fun findIndex(channels: List<Channel>, identity: String?): Int {
        val want = identity.orEmpty()
        val wantUrl = Schema.normalizeUrl(want)
        return channels.indexOfFirst { channel ->
            channel.id == want || (wantUrl.isNotEmpty() && Schema.normalizeUrl(channel.url) == wantUrl)
        }
    }

    /**
     * Insert or refresh a channel from a capture. Re-adding moves it to the top
     * and revives a tombstoned channel.
     */
    fun upsert(
        library: Library,
        incoming: Channel,
        nowMillis: Long = System.currentTimeMillis(),
        revive: Boolean = true
    ): Library {
        val base = migrate(library.channels, nowMillis)
        val record = sanitize(incoming, nowMillis) ?: return base
        val channels = base.channels.toMutableList()
        var index = findIndex(channels, record.id)
        if (index < 0) index = findIndex(channels, record.url)
        val now = Schema.formatMillis(nowMillis)

        if (index < 0) {
            channels.add(
                0,
                record.copy(
                    savedAt = Schema.isoOr(record.savedAt, now) ?: now,
                    updatedAt = Schema.isoOr(record.updatedAt, now) ?: now
                )
            )
        } else {
            val merged = mergeTwo(channels[index], record.copy(updatedAt = now), nowMillis) ?: channels[index]
            channels[index] = merged.copy(
                savedAt = now,
                updatedAt = now,
                deletedAt = if (revive) null else merged.deletedAt
            )
        }
        return Library(Schema.VERSION, finalize(channels, nowMillis))
    }

    fun setCategory(
        library: Library,
        identity: String?,
        category: String?,
        nowMillis: Long = System.currentTimeMillis()
    ): Library = patch(library, identity, nowMillis) { channel ->
        channel.copy(category = Schema.normCategory(category), customCategory = true)
    }

    fun rename(
        library: Library,
        identity: String?,
        title: String?,
        nowMillis: Long = System.currentTimeMillis()
    ): Library = patch(library, identity, nowMillis) { channel ->
        val clean = (title ?: "").take(500)
        channel.copy(title = clean, channelName = clean, customTitle = true)
    }

    private fun patch(
        library: Library,
        identity: String?,
        nowMillis: Long,
        change: (Channel) -> Channel
    ): Library {
        val base = migrate(library.channels, nowMillis)
        val channels = base.channels.toMutableList()
        val index = findIndex(channels, identity)
        if (index < 0) return base
        val now = Schema.formatMillis(nowMillis)
        val patched = change(channels[index]).copy(updatedAt = now)
        channels[index] = mergeTwo(channels[index], patched, nowMillis)?.copy(updatedAt = now) ?: channels[index]
        return Library(Schema.VERSION, finalize(channels, nowMillis))
    }

    fun remove(
        library: Library,
        identity: String?,
        nowMillis: Long = System.currentTimeMillis()
    ): Library {
        val base = migrate(library.channels, nowMillis)
        val channels = base.channels.toMutableList()
        val index = findIndex(channels, identity)
        if (index < 0) return base
        val now = Schema.formatMillis(nowMillis)
        channels[index] = channels[index].copy(deletedAt = now, updatedAt = now)
        return Library(Schema.VERSION, finalize(channels, nowMillis))
    }

    fun setHealth(library: Library, identity: String?, health: Health?): Library {
        val base = migrate(library.channels)
        val channels = base.channels.toMutableList()
        val index = findIndex(channels, identity)
        if (index < 0) return base
        // Deliberately does not touch updatedAt: health must not win a merge.
        channels[index] = channels[index].copy(health = Health.normalize(health))
        return Library(Schema.VERSION, channels)
    }

    fun clear(): Library = Library.empty()

    fun toExport(
        library: Library,
        device: DeviceInfo = DeviceInfo(),
        includeTombstones: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): ExportPayload {
        val base = migrate(library.channels, nowMillis)
        val channels = if (includeTombstones) base.channels else alive(base.channels)
        return ExportPayload(
            schemaVersion = Schema.VERSION,
            exportedAt = Schema.formatMillis(nowMillis),
            device = device.copy(
                name = device.name,
                app = device.app.ifEmpty { "Nookstead Player" },
                version = device.version
            ),
            categories = Schema.ASSIGNABLE_CATEGORIES,
            channels = channels
        )
    }
}
