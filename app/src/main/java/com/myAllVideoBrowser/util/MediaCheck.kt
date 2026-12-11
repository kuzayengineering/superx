package com.myAllVideoBrowser.util

import android.content.Context
import android.net.Uri
import com.antonkarpenko.ffmpegkit.FFmpegKitConfig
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

    /** Result of re-checking a saved video. [problem] is null when it plays to the end. */
    data class Playability(val claimedSeconds: Double?, val problem: String?)

    private fun inputFor(context: Context, uri: Uri): String? = when (uri.scheme) {
        "file", null -> uri.path
        else -> try {
            FFmpegKitConfig.getSafParameterForRead(context, uri)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Can [uri] be played all the way through? Reads the length the file claims,
     * then tries to read the last few seconds. A download that was cut off
     * still claims its full length but has nothing near the end.
     */
    fun checkPlayable(context: Context, uri: Uri): Playability {
        val input1 = inputFor(context, uri) ?: return Playability(null, "can't open the file")
        val info = try {
            FFprobeKit.getMediaInformation(input1)?.mediaInformation
        } catch (_: Throwable) {
            null
        }
        val claimed = info?.duration?.toDoubleOrNull()
        if (info == null || claimed == null || claimed <= 0) {
            return Playability(null, "the file is damaged and can't be read")
        }
        if (claimed < 10) return Playability(claimed, null)

        val hasVideo = info.streams?.any { it.type == "video" } == true
        val start = maxOf(0.0, claimed * 0.97 - 3)
        val input2 = inputFor(context, uri) ?: return Playability(claimed, null)
        val packets = try {
            val session = FFprobeKit.executeWithArguments(
                arrayOf(
                    "-v", "error",
                    "-read_intervals", String.format(java.util.Locale.US, "%.2f%%+4", start),
                    "-select_streams", if (hasVideo) "v:0" else "a:0",
                    "-show_entries", "packet=pts_time",
                    "-of", "csv=p=0",
                    input2
                )
            )
            (session.output ?: "").lineSequence().count { it.isNotBlank() && it[0].isDigit() }
        } catch (_: Throwable) {
            -1
        }
        return when {
            packets == 0 -> Playability(
                claimed, "cut off: it should be ${clock(claimed)} long but stops before the end"
            )
            else -> Playability(claimed, null)
        }
    }
}
