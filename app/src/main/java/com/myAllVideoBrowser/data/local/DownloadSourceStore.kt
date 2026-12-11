package com.myAllVideoBrowser.data.local

import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.tencent.mmkv.MMKV
import java.util.UUID

/**
 * Remembers where every download came from, even after it finishes.
 *
 * The normal download details are thrown away once a download succeeds, so a
 * video that later turns out to be broken could not be fetched again without
 * going back to the web page by hand. This store keeps a copy of those details
 * keyed by the video's name, so "Check recent downloads" can simply start the
 * download again.
 */
object DownloadSourceStore {
    private const val PREFIX = "src:"
    private const val MAX_ENTRIES = 1000
    private val kv: MMKV by lazy { MMKV.mmkvWithID("download_sources") }

    fun remember(videoInfo: VideoInfo) {
        val key = keyFor(videoInfo.title)
        if (key.isEmpty()) return
        try {
            kv.encode(PREFIX + key, VideoMetadataManager.toJson(videoInfo))
            trimIfNeeded()
        } catch (_: Throwable) {
        }
    }

    /**
     * Finds the details for a saved video file, e.g. "My video_cp1.mp4".
     * Looks in this store first, then among downloads that never finished.
     */
    fun findForFile(fileName: String): VideoInfo? {
        val key = keyFor(fileName.substringBeforeLast('.', fileName).replace(COPY_SUFFIX, ""))
        if (key.isEmpty()) return null
        val stored = try {
            kv.decodeString(PREFIX + key)?.let { VideoMetadataManager.fromJson(it) }
        } catch (_: Throwable) {
            null
        }
        if (stored != null && hasSource(stored)) return stored

        return VideoMetadataManager.allKeptIds().asSequence()
            .mapNotNull { VideoMetadataManager.getVideoInfo(it) }
            .filter { keyFor(it.title) == key && hasSource(it) }
            .maxByOrNull { it.timestamp }
    }

    /** A copy ready to be queued as a brand-new download. */
    fun freshCopy(videoInfo: VideoInfo): VideoInfo =
        videoInfo.copy(id = UUID.randomUUID().toString(), timestamp = System.currentTimeMillis())

    private fun hasSource(info: VideoInfo): Boolean =
        !info.firstDownloadUrl.isNullOrBlank() || info.originalUrl.isNotBlank()

    private val COPY_SUFFIX = Regex("_cp\\d+$")

    /** Letters and digits only, lower case: survives small changes in how names are cleaned. */
    private fun keyFor(name: String): String =
        name.lowercase().filter { it.isLetterOrDigit() }.take(200)

    private fun trimIfNeeded() {
        val keys = kv.allKeys() ?: return
        if (keys.size <= MAX_ENTRIES) return
        // Drop the oldest entries.
        keys.mapNotNull { k ->
            kv.decodeString(k)?.let { VideoMetadataManager.fromJson(it) }?.let { k to it.timestamp }
        }.sortedBy { it.second }
            .take(keys.size - MAX_ENTRIES)
            .forEach { kv.removeValueForKey(it.first) }
    }
}
