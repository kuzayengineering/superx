package com.myAllVideoBrowser.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.myAllVideoBrowser.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import okhttp3.OkHttpClient
import okhttp3.Request
import com.myAllVideoBrowser.util.AppUpdateLogic.Asset
import com.myAllVideoBrowser.util.AppUpdateLogic.Release
import com.myAllVideoBrowser.util.AppUpdateLogic.buildNumberOf
import com.myAllVideoBrowser.util.AppUpdateLogic.isNewer
import com.myAllVideoBrowser.util.AppUpdateLogic.parseRelease
import com.myAllVideoBrowser.util.AppUpdateLogic.pickAsset
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Self-updater for builds published as GitHub Releases of this repository
 * (see .github/workflows/android.yml). On startup it checks, at most every few
 * hours, whether a newer release exists; if so it offers to download the APK
 * that matches this phone's CPU type and hands it to Android's installer.
 *
 * Release builds are named "<version>-k<build number>" and tagged
 * "v<version>-k<build number>"; the build number is what gets compared.
 * Builds without a build number (local/dev builds) never prompt on startup.
 */
object AppUpdater {
    private const val REPO = "kuzayengineering/superx"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases/latest"
    const val SOURCE_PAGE = "https://github.com/$REPO"

    private const val PREFS = "app_updater"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_SNOOZED_BUILD = "snoozed_build"
    private const val KEY_SNOOZED_AT = "snoozed_at"
    private const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
    private const val SNOOZE_MS = 24L * 60 * 60 * 1000
    private const val APK_MIME = "application/vnd.android.package-archive"

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var running: Job? = null

    // ---------------------------------------------------------------------
    // UI entry points
    // ---------------------------------------------------------------------

    /** Quiet check on app start: only shows something if an update is available. */
    fun checkOnStartup(activity: Activity) {
        if (buildNumberOf(BuildConfig.VERSION_NAME) == null) return // dev build
        val prefs = prefs(activity)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_CHECK, 0) < CHECK_INTERVAL_MS) return
        check(activity, userInitiated = false)
    }

    /** Check started by the user (About screen): always reports a result. */
    fun checkNow(activity: Activity) = check(activity, userInitiated = true)

    private fun check(activity: Activity, userInitiated: Boolean) {
        val owner = activity as? LifecycleOwner ?: return
        if (running?.isActive == true) return
        running = owner.lifecycleScope.launch {
            val release = try {
                withContext(Dispatchers.IO) { fetchLatest() }
            } catch (e: Throwable) {
                AppLogger.w("Update check failed: ${e.message}")
                if (userInitiated) toast(activity, "Couldn't check for updates. Check your connection.")
                return@launch
            }
            prefs(activity).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
            cleanOldDownloads(activity)

            if (release == null || !isNewer(release, BuildConfig.VERSION_NAME)) {
                if (userInitiated) {
                    val msg = if (buildNumberOf(BuildConfig.VERSION_NAME) == null)
                        "This is a development build; automatic updates are off."
                    else "You have the latest version (${BuildConfig.VERSION_NAME})."
                    toast(activity, msg)
                }
                return@launch
            }

            if (!userInitiated && isSnoozed(activity, release.buildNumber)) return@launch
            if (activity.isFinishing || activity.isDestroyed) return@launch
            showUpdateAvailable(activity, release)
        }
    }

    private fun fetchLatest(): Release? {
        val req = Request.Builder()
            .url(LATEST_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .build()
        client.newCall(req).execute().use { res ->
            if (res.code == 404) return null // no releases yet
            if (!res.isSuccessful) throw IOException("GitHub returned HTTP ${res.code}")
            return parseRelease(res.body.string())
        }
    }

    private fun showUpdateAvailable(activity: Activity, release: Release) {
        val asset = pickAsset(release.assets, Build.SUPPORTED_ABIS.toList())
        val version = release.tag.removePrefix("v")
        val sizeText = asset?.size?.takeIf { it > 0 }
            ?.let { " (" + FileUtil.getFileSizeReadable(it.toDouble()) + ")" } ?: ""

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle("Update available")
            .setMessage(
                "A new version of SuperXKE is available.\n\n" +
                        "Installed: ${BuildConfig.VERSION_NAME}\nNew: $version$sizeText"
            )
            .setNegativeButton("Later") { _, _ ->
                prefs(activity).edit()
                    .putInt(KEY_SNOOZED_BUILD, release.buildNumber)
                    .putLong(KEY_SNOOZED_AT, System.currentTimeMillis())
                    .apply()
            }

        if (asset != null) {
            builder.setPositiveButton("Install") { _, _ -> downloadAndInstall(activity, asset) }
        } else {
            builder.setPositiveButton("Open download page") { _, _ ->
                openUrl(activity, release.pageUrl.ifEmpty { RELEASES_PAGE })
            }
        }
        builder.show()
    }

    private fun downloadAndInstall(activity: Activity, asset: Asset) {
        val owner = activity as? LifecycleOwner ?: return
        val target = File(updatesDir(activity), asset.name)

        // Already downloaded earlier (e.g. before granting the install permission)?
        if (target.exists() && asset.size > 0 && target.length() == asset.size) {
            install(activity, target)
            return
        }

        val progressDialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Downloading update")
            .setMessage("Starting…")
            .setCancelable(false)
            .setNegativeButton("Cancel", null)
            .create()

        val job = owner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    download(asset, target) { percent ->
                        launch(Dispatchers.Main) {
                            progressDialog.setMessage("${asset.name}\n\n$percent%")
                        }
                    }
                }
                progressDialog.dismiss()
                install(activity, target)
            } catch (e: Throwable) {
                progressDialog.dismiss()
                target.delete()
                if (isActive) {
                    AppLogger.w("Update download failed: ${e.message}")
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("Update failed")
                        .setMessage("The download didn't finish: ${e.message}\n\nYou can try again later or download it from the GitHub page.")
                        .setPositiveButton("Open download page") { _, _ -> openUrl(activity, RELEASES_PAGE) }
                        .setNegativeButton("Close", null)
                        .show()
                }
            }
        }
        progressDialog.setOnShowListener {
            progressDialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                job.cancel()
                progressDialog.dismiss()
            }
        }
        progressDialog.show()
    }

    private suspend fun download(asset: Asset, target: File, onPercent: (Int) -> Unit) {
        val partial = File(target.path + ".part")
        val req = Request.Builder().url(asset.url).build()
        val call = client.newCall(req)
        val ctx = kotlin.coroutines.coroutineContext
        call.execute().use { res ->
            if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
            val total = res.body.contentLength().takeIf { it > 0 } ?: asset.size
            var copied = 0L
            var lastPercent = -1
            res.body.byteStream().use { input ->
                partial.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (!ctx.isActive) {
                            call.cancel()
                            throw IOException("Cancelled")
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        copied += n
                        if (total > 0) {
                            val p = (copied * 100 / total).toInt()
                            if (p != lastPercent) {
                                lastPercent = p
                                onPercent(p)
                            }
                        }
                    }
                }
            }
            if (asset.size > 0 && copied != asset.size) {
                throw IOException("incomplete download ($copied of ${asset.size} bytes)")
            }
        }
        if (!partial.renameTo(target)) throw IOException("couldn't save the update file")
    }

    private fun install(activity: Activity, apk: File) {
        // Android asks once per app whether it may install other apps.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("One-time permission needed")
                .setMessage(
                    "To install updates, Android needs you to allow SuperXKE to install apps.\n\n" +
                            "On the next screen, turn on \"Allow from this source\", then come back " +
                            "and tap Install again."
                )
                .setPositiveButton("Open settings") { _, _ ->
                    try {
                        activity.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                "package:${activity.packageName}".toUri()
                            )
                        )
                    } catch (_: Throwable) {
                        toast(activity, "Open Settings > Apps > SuperXKE > Install unknown apps")
                    }
                    // Ask again the next time the app opens.
                    prefs(activity).edit().putLong(KEY_LAST_CHECK, 0).apply()
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        try {
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".provider", apk)
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, APK_MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Throwable) {
            AppLogger.e("Couldn't launch installer: ${e.message}")
            toast(activity, "Couldn't open the installer. Download the update from GitHub instead.")
            openUrl(activity, RELEASES_PAGE)
        }
    }

    // ---------------------------------------------------------------------

    private fun isSnoozed(context: Context, build: Int): Boolean {
        val p = prefs(context)
        return p.getInt(KEY_SNOOZED_BUILD, -1) == build &&
                System.currentTimeMillis() - p.getLong(KEY_SNOOZED_AT, 0) < SNOOZE_MS
    }

    private fun updatesDir(context: Context) = File(context.cacheDir, "updates").apply { mkdirs() }

    /** Removes downloaded update files once they're no longer needed. */
    private fun cleanOldDownloads(context: Context) {
        val current = buildNumberOf(BuildConfig.VERSION_NAME)
        updatesDir(context).listFiles()?.forEach { f ->
            // File names look like "SuperXKE-0.9.2.2-k17-arm64-v8a.apk".
            val build = Regex("""-k(\d+)-""").find(f.name)?.groupValues?.get(1)?.toIntOrNull()
            if (build == null || current == null || build <= current || f.name.endsWith(".part")) f.delete()
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun openUrl(activity: Activity, url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: Throwable) {
        }
    }

    private fun toast(context: Context, msg: String) =
        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
}
