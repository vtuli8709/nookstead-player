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
        val cutoff = nowMillis - Schema.TOMBSTONE_MS
        // Parse timestamps once per channel instead of inside the comparator:
        // ISO parsing is expensive and dominated large-library syncs.
        class Keyed(val channel: Channel, val ts: Long, val saved: Long, val deleted: Boolean)
        val keyed = ArrayList<Keyed>(channels.size)
        for (channel in channels) {
            val deleted = !channel.deletedAt.isNullOrEmpty()
            if (deleted) {
                val delMs = Schema.parseMillis(channel.deletedAt)
                if (delMs == null || delMs < cutoff) continue
            }
            val savedMs = Schema.parseMillis(channel.savedAt) ?: 0L
            val ts = Schema.parseMillis(channel.updatedAt) ?: savedMs
            keyed.add(Keyed(channel, ts, savedMs, deleted))
        }
        keyed.sortWith(
            compareByDescending<Keyed> { it.ts }
                .thenByDescending { it.saved }
        )
        // Two channels sharing an id break list keys, selection and playback.
        val seenIds = HashSet<String>(keyed.size * 2)
        fun uniqueId(channel: Channel): Channel {
            if (channel.id.isNotEmpty() && seenIds.add(channel.id)) return channel
            var id: String
            do {
                id = Schema.newId()
            } while (!seenIds.add(id))
            return channel.copy(id = id)
        }
        val alive = ArrayList<Channel>(minOf(keyed.size, Schema.MAX_CHANNELS))
        val dead = ArrayList<Channel>()
        for (entry in keyed) {
            if (entry.deleted) {
                if (dead.size < Schema.MAX_CHANNELS) dead.add(uniqueId(entry.channel))
            } else if (alive.size < Schema.MAX_CHANNELS) {
                alive.add(uniqueId(entry.channel))
            }
        }
        return alive + dead
    }

    /** Canonicalize a list; deduplicates by normalized URL and ensures unique ids. */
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
        // Re-assign ids that collide across two different URLs (bad imports or
        // old sync bugs) so every channel has a stable unique identity.
        val usedIds = HashSet<String>(byKey.size * 2)
        val unique = ArrayList<Channel>(byKey.size)
        for (record in byKey.values) {
            if (record.id.isNotEmpty() && usedIds.add(record.id)) {
                unique.add(record)
            } else {
                var id: String
                do {
                    id = Schema.newId()
                } while (!usedIds.add(id))
                unique.add(record.copy(id = id))
            }
        }
        return Library(Schema.VERSION, finalize(unique, nowMillis))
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
        // Index lookups: the old `out.indexOfFirst { it === hit }` made every
        // merge O(n^2) on large libraries.
        val indexById = HashMap<String, Int>(out.size * 2)
        val indexByUrl = HashMap<String, Int>(out.size * 2)
        for (index in out.indices) {
            val channel = out[index]
            if (channel.id.isNotEmpty()) indexById.putIfAbsent(channel.id, index)
            indexByUrl.putIfAbsent(Schema.normalizeUrl(channel.url), index)
        }

        var added = 0
        var updated = 0
        for (record in incomingMigrated.channels) {
            val clean = record.copy(health = null)
            val norm = Schema.normalizeUrl(clean.url)
            val hitIndex = (if (clean.id.isNotEmpty()) indexById[clean.id] else null)
                ?: indexByUrl[norm]
            if (hitIndex == null) {
                val newIndex = out.size
                out.add(clean)
                if (clean.id.isNotEmpty()) indexById.putIfAbsent(clean.id, newIndex)
                indexByUrl.putIfAbsent(norm, newIndex)
                added += 1
                continue
            }
            val hit = out[hitIndex]
            val merged = mergeTwo(hit, clean, nowMillis) ?: continue
            out[hitIndex] = merged
            if (merged.id.isNotEmpty()) indexById[merged.id] = hitIndex
            indexByUrl[Schema.normalizeUrl(merged.url)] = hitIndex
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

    /**
     * Updates a channel's playable URL in place after a temporary signed link
     * expired and was re-resolved from its source page. The id, title, category
     * and savedAt survive, so other devices update the same record on sync.
     * Health is cleared because the old 403/expired result no longer applies.
     */
    fun updateStreamLink(
        library: Library,
        identity: String?,
        newUrl: String,
        pageUrl: String? = null,
        referer: String? = null,
        origin: String? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): Library {
        val base = migrate(library.channels, nowMillis)
        val cleanUrl = Schema.str(newUrl, 2000)
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) return base
        val channels = base.channels.toMutableList()
        val index = findIndex(channels, identity)
        if (index < 0) return base
        val current = channels[index]
        if (current.deletedAt != null) return base
        val cleanPage = pageUrl?.trim()?.substringBefore('#')?.takeIf {
            it.startsWith("http://") || it.startsWith("https://")
        }.orEmpty()
        val cleanReferer = referer?.trim()?.takeIf {
            it.startsWith("http://") || it.startsWith("https://")
        }.orEmpty()
        val cleanOrigin = origin?.trim()?.takeIf {
            it.startsWith("http://") || it.startsWith("https://")
        }.orEmpty()
        val nextPage = cleanPage.ifEmpty { current.pageUrl }
        val nextReferer = cleanReferer.ifEmpty { current.referer }
        val nextOrigin = cleanOrigin.ifEmpty { current.origin }
        if (cleanUrl == current.url && nextPage == current.pageUrl &&
            nextReferer == current.referer && nextOrigin == current.origin &&
            current.health == null
        ) return base
        channels[index] = current.copy(
            url = cleanUrl,
            pageUrl = nextPage,
            referer = nextReferer,
            origin = nextOrigin,
            updatedAt = Schema.formatMillis(nowMillis),
            health = null
        )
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
        val want = identity.orEmpty()
        if (want.isEmpty()) return migrate(library.channels, nowMillis)
        return removeMany(library, listOf(want), nowMillis)
    }

    /** Tombstones many channels in one pass (one migrate + one finalize). */
    fun removeMany(
        library: Library,
        identities: Collection<String>,
        nowMillis: Long = System.currentTimeMillis()
    ): Library {
        val base = migrate(library.channels, nowMillis)
        if (identities.isEmpty()) return base
        val wanted = identities.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return base
        val wantedUrls = wanted.map { Schema.normalizeUrl(it) }.filter { it.isNotEmpty() }.toSet()
        val now = Schema.formatMillis(nowMillis)
        var changed = false
        val channels = base.channels.map { channel ->
            if (channel.deletedAt == null && (channel.id in wanted || Schema.normalizeUrl(channel.url) in wantedUrls)) {
                changed = true
                channel.copy(deletedAt = now, updatedAt = now)
            } else {
                channel
            }
        }
        if (!changed) return base
        return Library(Schema.VERSION, finalize(channels, nowMillis))
    }

    /** Insert or refresh several captures with a single canonicalization pass. */
    fun upsertMany(
        library: Library,
        incoming: List<Channel>,
        nowMillis: Long = System.currentTimeMillis(),
        revive: Boolean = true
    ): Library {
        val base = migrate(library.channels, nowMillis)
        if (incoming.isEmpty()) return base
        val channels = base.channels.toMutableList()
        val indexById = HashMap<String, Int>(channels.size * 2)
        val indexByUrl = HashMap<String, Int>(channels.size * 2)
        for (index in channels.indices) {
            val c = channels[index]
            if (c.id.isNotEmpty()) indexById.putIfAbsent(c.id, index)
            indexByUrl.putIfAbsent(Schema.normalizeUrl(c.url), index)
        }
        val now = Schema.formatMillis(nowMillis)
        for (raw in incoming) {
            val record = sanitize(raw, nowMillis) ?: continue
            val norm = Schema.normalizeUrl(record.url)
            var index = if (record.id.isNotEmpty()) indexById[record.id] else null
            if (index == null) index = indexByUrl[norm]
            if (index == null) {
                val added = record.copy(
                    savedAt = Schema.isoOr(record.savedAt, now) ?: now,
                    updatedAt = Schema.isoOr(record.updatedAt, now) ?: now
                )
                val newIndex = channels.size
                channels.add(added)
                if (added.id.isNotEmpty()) indexById.putIfAbsent(added.id, newIndex)
                indexByUrl.putIfAbsent(norm, newIndex)
            } else {
                val existing = channels[index]
                val merged = mergeTwo(existing, record.copy(updatedAt = now), nowMillis) ?: existing
                val updatedRecord = merged.copy(
                    savedAt = now,
                    updatedAt = now,
                    deletedAt = if (revive) null else merged.deletedAt
                )
                channels[index] = updatedRecord
                if (updatedRecord.id.isNotEmpty()) indexById[updatedRecord.id] = index
                indexByUrl[Schema.normalizeUrl(updatedRecord.url)] = index
            }
        }
        return Library(Schema.VERSION, finalize(channels, nowMillis))
    }

    /**
     * Updates health for one channel in place. Health is device-local and
     * never changes ordering, so this avoids a full migrate/finalize pass
     * (which used to make a health check of 500 channels cost seconds).
     */
    fun setHealth(library: Library, identity: String?, health: Health?): Library {
        val want = identity.orEmpty()
        if (want.isEmpty()) return library
        val wantUrl = Schema.normalizeUrl(want)
        val normalized = Health.normalize(health)
        var changed = false
        val channels = library.channels.map { channel ->
            val hit = channel.id == want ||
                (wantUrl.isNotEmpty() && Schema.normalizeUrl(channel.url) == wantUrl)
            if (hit && channel.health != normalized) {
                changed = true
                channel.copy(health = normalized)
            } else {
                channel
            }
        }
        // Deliberately does not touch updatedAt: health must not win a merge.
        return if (changed) Library(library.schemaVersion, channels) else library
    }

    /** Batch form of [setHealth] keyed by channel id; one list copy total. */
    fun setHealthBatch(library: Library, byId: Map<String, Health?>): Library {
        if (byId.isEmpty()) return library
        var changed = false
        val channels = library.channels.map { channel ->
            if (!byId.containsKey(channel.id)) {
                channel
            } else {
                val normalized = Health.normalize(byId[channel.id])
                if (normalized == channel.health) {
                    channel
                } else {
                    changed = true
                    channel.copy(health = normalized)
                }
            }
        }
        return if (changed) Library(library.schemaVersion, channels) else library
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
