package com.vtuli8709.nookstead.mobile.browser

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class BrowserBookmark(val url: String, val title: String)

data class BrowserQuickLink(val url: String, val title: String)

/** A tab that is remembered across browser sessions. */
data class BrowserTabSnapshot(val url: String, val title: String)

data class BrowserHistoryEntry(
    val url: String,
    val title: String,
    val visitedAt: Long
)

/** Search engines offered for non-URL input in the address bar. */
enum class SearchEngine(val id: String, val label: String, val queryUrl: String) {
    DUCKDUCKGO("duckduckgo", "DuckDuckGo", "https://duckduckgo.com/?q="),
    GOOGLE("google", "Google", "https://www.google.com/search?q="),
    BING("bing", "Bing", "https://www.bing.com/search?q="),
    BRAVE("brave", "Brave", "https://search.brave.com/search?q=");

    companion object {
        fun fromId(id: String?): SearchEngine =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: DUCKDUCKGO
    }
}

/**
 * Small persistent store for the in-app browser: last opened page, desktop
 * mode preference, bookmarks and a capped browsing history. Kept separate
 * from the channel library so clearing browser data never touches saved
 * streams or desktop pairing.
 */
object BrowserStore {
    private const val PREFS = "nookstead-browser"
    private const val KEY_LAST_URL = "last_url"
    private const val KEY_DESKTOP = "desktop_mode"
    private const val KEY_BOOKMARKS = "bookmarks"
    private const val KEY_HISTORY = "history"
    private const val KEY_SEARCH_ENGINE = "search_engine"
    private const val KEY_QUICK_LINKS = "quick_links"
    private const val KEY_TABS = "tabs"
    private const val KEY_TABS_ACTIVE = "tabs_active"
    private const val MAX_HISTORY = 60
    private const val MAX_QUICK_LINKS = 8

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lastUrl(context: Context): String =
        prefs(context).getString(KEY_LAST_URL, "").orEmpty()

    fun setLastUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_LAST_URL, url).apply()
    }

    fun desktopMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DESKTOP, false)

    fun setDesktopMode(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_DESKTOP, on).apply()
    }

    fun searchEngine(context: Context): SearchEngine =
        SearchEngine.fromId(prefs(context).getString(KEY_SEARCH_ENGINE, null))

    fun setSearchEngine(context: Context, engine: SearchEngine) {
        prefs(context).edit().putString(KEY_SEARCH_ENGINE, engine.id).apply()
    }

    @Synchronized
    fun bookmarks(context: Context): List<BrowserBookmark> {
        val raw = prefs(context).getString(KEY_BOOKMARKS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<BrowserBookmark>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isEmpty()) continue
                out.add(BrowserBookmark(url, o.optString("title").trim()))
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeBookmarks(context: Context, list: List<BrowserBookmark>) {
        val arr = JSONArray()
        for (b in list) {
            arr.put(JSONObject().put("url", b.url).put("title", b.title))
        }
        prefs(context).edit().putString(KEY_BOOKMARKS, arr.toString()).apply()
    }

    @Synchronized
    fun addBookmark(context: Context, bookmark: BrowserBookmark) {
        val next = bookmarks(context).filter { it.url != bookmark.url }
        writeBookmarks(context, listOf(bookmark) + next)
    }

    @Synchronized
    fun removeBookmark(context: Context, url: String) {
        writeBookmarks(context, bookmarks(context).filter { it.url != url })
    }

    @Synchronized
    fun history(context: Context): List<BrowserHistoryEntry> {
        val raw = prefs(context).getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<BrowserHistoryEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isEmpty()) continue
                out.add(
                    BrowserHistoryEntry(
                        url = url,
                        title = o.optString("title").trim(),
                        visitedAt = o.optLong("ts", 0L)
                    )
                )
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeHistory(context: Context, list: List<BrowserHistoryEntry>) {
        val arr = JSONArray()
        for (h in list) {
            arr.put(
                JSONObject()
                    .put("url", h.url)
                    .put("title", h.title)
                    .put("ts", h.visitedAt)
            )
        }
        prefs(context).edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    @Synchronized
    fun addHistory(context: Context, url: String, title: String) {
        if (!StreamDetector.isHttp(url)) return
        val clean = url.trim()
        if (clean.isEmpty()) return
        val existing = history(context).firstOrNull { it.url == clean }
        val merged = BrowserHistoryEntry(
            url = clean,
            title = title.trim().ifEmpty { existing?.title.orEmpty() },
            visitedAt = System.currentTimeMillis()
        )
        val next = (listOf(merged) + history(context).filter { it.url != clean }).take(MAX_HISTORY)
        writeHistory(context, next)
    }

    @Synchronized
    fun updateHistoryTitle(context: Context, url: String, title: String) {
        val cleanTitle = title.trim()
        if (url.isBlank() || cleanTitle.isEmpty()) return
        val list = history(context)
        val index = list.indexOfFirst { it.url == url }
        if (index < 0 || list[index].title == cleanTitle) return
        val next = list.toMutableList()
        next[index] = next[index].copy(title = cleanTitle)
        writeHistory(context, next)
    }

    @Synchronized
    fun clearHistory(context: Context) {
        prefs(context).edit().remove(KEY_HISTORY).apply()
    }

    /* ---------- quick links (Home shortcuts, separate from bookmarks) ---------- */

    @Synchronized
    fun quickLinks(context: Context): List<BrowserQuickLink> {
        val raw = prefs(context).getString(KEY_QUICK_LINKS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<BrowserQuickLink>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isEmpty()) continue
                out.add(BrowserQuickLink(url, o.optString("title").trim()))
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeQuickLinks(context: Context, list: List<BrowserQuickLink>) {
        val arr = JSONArray()
        for (q in list) {
            arr.put(JSONObject().put("url", q.url).put("title", q.title))
        }
        prefs(context).edit().putString(KEY_QUICK_LINKS, arr.toString()).apply()
    }

    @Synchronized
    fun addQuickLink(context: Context, link: BrowserQuickLink) {
        val next = (listOf(link) + quickLinks(context).filter { it.url != link.url }).take(MAX_QUICK_LINKS)
        writeQuickLinks(context, next)
    }

    @Synchronized
    fun removeQuickLink(context: Context, url: String) {
        writeQuickLinks(context, quickLinks(context).filter { it.url != url })
    }

    /* ---------- tabs ---------- */

    @Synchronized
    fun tabs(context: Context): List<BrowserTabSnapshot> {
        val raw = prefs(context).getString(KEY_TABS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<BrowserTabSnapshot>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(BrowserTabSnapshot(o.optString("url").trim(), o.optString("title").trim()))
            }
            out
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun activeTabIndex(context: Context): Int = prefs(context).getInt(KEY_TABS_ACTIVE, 0)

    @Synchronized
    fun saveTabs(context: Context, tabs: List<BrowserTabSnapshot>, activeIndex: Int) {
        val arr = JSONArray()
        for (t in tabs) {
            arr.put(JSONObject().put("url", t.url).put("title", t.title))
        }
        prefs(context).edit()
            .putString(KEY_TABS, arr.toString())
            .putInt(KEY_TABS_ACTIVE, activeIndex.coerceAtLeast(0))
            .apply()
    }

    @Synchronized
    fun clearTabs(context: Context) {
        prefs(context).edit().remove(KEY_TABS).remove(KEY_TABS_ACTIVE).apply()
    }
}
