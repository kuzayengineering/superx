package com.myAllVideoBrowser.util

import org.json.JSONObject

/**
 * Decision logic for [AppUpdater], kept free of Android classes so it can be
 * tested on its own: reading GitHub's "latest release" reply, comparing build
 * numbers, and choosing the APK for this phone's CPU type.
 */
object AppUpdateLogic {
    data class Asset(val name: String, val url: String, val size: Long)

    data class Release(
        val tag: String,
        val buildNumber: Int,
        val notes: String,
        val pageUrl: String,
        val assets: List<Asset>,
    )

    /** "0.9.2.2-k17" or "v0.9.2.2-k17" -> 17; anything else -> null. */
    fun buildNumberOf(version: String): Int? =
        Regex("""-k(\d+)$""").find(version.trim())?.groupValues?.get(1)?.toIntOrNull()

    fun parseRelease(json: String): Release? {
        val o = JSONObject(json)
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
        val tag = o.optString("tag_name")
        val build = buildNumberOf(tag) ?: return null
        val assetsJson = o.optJSONArray("assets")
        val assets = (0 until (assetsJson?.length() ?: 0)).mapNotNull { i ->
            val a = assetsJson!!.optJSONObject(i) ?: return@mapNotNull null
            val name = a.optString("name")
            val url = a.optString("browser_download_url")
            if (!name.endsWith(".apk", ignoreCase = true) || url.isEmpty()) null
            else Asset(name, url, a.optLong("size", -1))
        }
        return Release(tag, build, o.optString("body"), o.optString("html_url"), assets)
    }

    /** Picks the APK for the phone's preferred CPU types, else the universal one. */
    fun pickAsset(assets: List<Asset>, supportedAbis: List<String>): Asset? {
        for (abi in supportedAbis) {
            assets.firstOrNull { it.name.endsWith("-$abi.apk", ignoreCase = true) }?.let { return it }
        }
        assets.firstOrNull { it.name.contains("universal", ignoreCase = true) }?.let { return it }
        return assets.singleOrNull()
    }

    fun isNewer(release: Release, currentVersionName: String): Boolean {
        val current = buildNumberOf(currentVersionName) ?: return false
        return release.buildNumber > current
    }

}
