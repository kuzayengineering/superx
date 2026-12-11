package com.myAllVideoBrowser.util

import com.antonkarpenko.ffmpegkit.FFprobeKit
import java.io.File

/**
 * Checks that a downloaded video is as long as it should be.
 *
 * A download can "finish" with a file that only plays part of the way, for
 * example when one piece of the video was damaged and the joining step quietly
 * stopped there. Measuring the finished file catches that.
 */
object MediaCheck {
    /** A file at least this fraction of the expected length counts as complete. */
    const val COMPLETE_FRACTION = 0.95

    /** Playable length of [file] in seconds, or null if it can't be read. */
    fun durationSeconds(file: File): Double? {
        return try {
            val info = FFprobeKit.getMediaInformation(file.absolutePath)?.mediaInformation
            info?.duration?.toDoubleOrNull()?.takeIf { it > 0 }
        } catch (e: Throwable) {
            AppLogger.d("MediaCheck: could not read $file: $e")
            null
        }
    }

    /**
     * Returns null if [file] looks complete (or can't be judged), otherwise a
     * short message like "plays 31:20 of 2:44:04".
     */
    fun shortfall(file: File, expectedSeconds: Double): String? {
        if (expectedSeconds < 30) return null // too short to judge reliably
        val actual = durationSeconds(file) ?: return null
        if (actual >= expectedSeconds * COMPLETE_FRACTION) return null
        return "plays ${clock(actual)} of ${clock(expectedSeconds)}"
    }

    fun clock(seconds: Double): String {
        val s = seconds.toLong()
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec)
        else String.format(java.util.Locale.US, "%d:%02d", m, sec)
    }
}
