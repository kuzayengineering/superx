package com.myAllVideoBrowser.util

import com.tencent.mmkv.MMKV

/**
 * Remembers which web page a detected video link came from.
 *
 * Many sites hand out video links that only work for a limited time. When a
 * long download outlives its link, the downloader can reopen the page,
 * press play and pick up a fresh link (see LinkRefresher) - but only if it
 * knows which page to open.
 */
object PageUrlStore {
    private const val PREFIX = "page_url_for:"
    private val kv: MMKV by lazy { MMKV.mmkvWithID("page_url_store") }

    fun put(mediaUrl: String, pageUrl: String?) {
        if (mediaUrl.isBlank() || pageUrl.isNullOrBlank()) return
        if (!pageUrl.startsWith("http") || pageUrl == mediaUrl) return
        try {
            kv.encode(PREFIX + mediaUrl, pageUrl)
        } catch (_: Throwable) {
        }
    }

    fun get(mediaUrl: String): String? {
        return try {
            kv.decodeString(PREFIX + mediaUrl)?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }
}
