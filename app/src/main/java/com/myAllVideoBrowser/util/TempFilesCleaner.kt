package com.myAllVideoBrowser.util

import java.io.File

/**
 * Removes leftover pieces of downloads from the app's temporary folder.
 *
 * Each download keeps its unfinished pieces in tmpDir/<taskId> (plus small
 * "<taskId>.PENDING" / ".DOWNLOADING" marker files). Pieces of downloads that
 * were deleted, finished or abandoned were never removed, and over time they
 * can fill many gigabytes - enough to fill the phone and stall the browser.
 */
object TempFilesCleaner {
    // Never touch anything changed in the last few minutes: it may belong to a
    // download that is just starting and isn't in the list yet.
    private const val RECENT_MS = 10 * 60 * 1000L

    private fun taskIdOf(f: File): String =
        f.name.removeSuffix(".PENDING").removeSuffix(".DOWNLOADING")

    private fun isRecent(f: File, now: Long): Boolean =
        now - f.lastModified() < RECENT_MS

    /** Everything in [tmpDir] that doesn't belong to one of [keepIds]. */
    fun leftovers(tmpDir: File, keepIds: Set<String>): List<File> {
        val now = System.currentTimeMillis()
        return (tmpDir.listFiles() ?: emptyArray()).filter { f ->
            taskIdOf(f) !in keepIds && !isRecent(f, now)
        }
    }

    fun sizeOf(files: List<File>): Long = files.sumOf { f ->
        if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length()
    }

    /** Deletes the leftovers; returns how many bytes were freed. */
    fun clean(tmpDir: File, keepIds: Set<String>): Long {
        val files = leftovers(tmpDir, keepIds)
        var freed = 0L
        for (f in files) {
            val size = sizeOf(listOf(f))
            val ok = try {
                if (f.isDirectory) f.deleteRecursively() else f.delete()
            } catch (_: Throwable) {
                false
            }
            if (ok) freed += size
        }
        if (files.isNotEmpty()) {
            AppLogger.d("TempFilesCleaner: removed ${files.size} leftovers, freed $freed bytes")
        }
        return freed
    }
}
