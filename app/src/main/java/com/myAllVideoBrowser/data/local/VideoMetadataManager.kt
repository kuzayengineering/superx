package com.myAllVideoBrowser.data.local

import com.google.gson.GsonBuilder
import com.myAllVideoBrowser.data.local.room.entity.VideoInfo
import com.myAllVideoBrowser.data.local.room.entity.VideFormatEntityList
import com.myAllVideoBrowser.util.RequestListTypeAdapter
import com.tencent.mmkv.MMKV

object VideoMetadataManager {
    private val kv = MMKV.defaultMMKV()
    private val gson = GsonBuilder()
        .registerTypeAdapter(RequestListTypeAdapter.TYPE, RequestListTypeAdapter())
        .create()

    fun saveVideoInfo(id: String, videoInfo: VideoInfo) {
        val json = gson.toJson(videoInfo)
        kv.encode(id, json)
    }

    fun toJson(videoInfo: VideoInfo): String = gson.toJson(videoInfo)

    /** All downloads whose details are still kept (unfinished or failed ones). */
    fun allKeptIds(): List<String> = try {
        kv.allKeys()?.filter { UUID_RE.matches(it) } ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    private val UUID_RE = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    fun getVideoInfo(id: String): VideoInfo? {
        val json = try { kv.decodeString(id) } catch (_: Throwable) { null } ?: return null
        return fromJson(json)
    }

    fun fromJson(json: String): VideoInfo? {
        return try {
            gson.fromJson(json, VideoInfo::class.java)?.apply {
                // Manually enforce non-nullability to prevent GSON reflection bypass
                if (formats == null) {
                    formats = VideFormatEntityList(emptyList())
                } else if (formats.formats == null) {
                    // Re-initialize if the internal list was set to null by GSON
                    formats = VideFormatEntityList(emptyList())
                }
                
                if (downloadUrls == null) {
                    downloadUrls = emptyList()
                }
                
                if (title == null) title = ""
                if (ext == null) ext = ""
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun deleteVideoInfo(id: String) {
        kv.removeValueForKey(id)
    }
}
