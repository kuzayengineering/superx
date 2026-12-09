package com.myAllVideoBrowser.ui.main.home.browser.webTab

import com.myAllVideoBrowser.util.AppLogger
import com.tencent.mmkv.MMKV
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the browser's open tabs (address, title, which one was showing) in
 * storage, so they come back after Android closes the app in the background
 * or after an update - not only while the app stays in memory.
 */
object SavedTabsStore {
    private const val KEY_TABS = "saved_browser_tabs"
    private const val KEY_CURRENT = "saved_browser_current_tab"
    private const val MAX_TABS = 30
    private val kv: MMKV by lazy { MMKV.mmkvWithID("browser_tabs") }

    data class Saved(val tabs: List<WebTab>, val currentIndex: Int)

    /** [tabs] includes the home tab at index 0, which is never saved. */
    fun save(tabs: List<WebTab>, currentIndex: Int) {
        try {
            val arr = JSONArray()
            var savedCurrent = 0
            var n = 0
            tabs.forEachIndexed { i, tab ->
                if (tab.isHome() || !tab.getUrl().startsWith("http") || n >= MAX_TABS) return@forEachIndexed
                n++
                arr.put(
                    JSONObject()
                        .put("id", tab.id)
                        .put("url", tab.getUrl())
                        .put("title", tab.getTitle())
                )
                if (i == currentIndex) savedCurrent = n // position after the home tab
            }
            kv.encode(KEY_TABS, arr.toString())
            kv.encode(KEY_CURRENT, savedCurrent)
        } catch (e: Throwable) {
            AppLogger.d("SavedTabsStore: save failed: $e")
        }
    }

    /** Returns the saved tabs (without the home tab) and the index to show (0 = home). */
    fun load(): Saved {
        return try {
            val arr = JSONArray(kv.decodeString(KEY_TABS) ?: "[]")
            val tabs = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val url = o.optString("url")
                if (!url.startsWith("http")) return@mapNotNull null
                WebTab(
                    url,
                    o.optString("title").ifEmpty { null },
                    id = o.optString("id").ifEmpty { java.util.UUID.randomUUID().toString() }
                )
            }
            val current = kv.decodeInt(KEY_CURRENT, 0).coerceIn(0, tabs.size)
            Saved(tabs, current)
        } catch (e: Throwable) {
            AppLogger.d("SavedTabsStore: load failed: $e")
            Saved(emptyList(), 0)
        }
    }
}
