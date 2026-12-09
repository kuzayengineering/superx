package com.myAllVideoBrowser.util.downloaders

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.myAllVideoBrowser.R
import com.myAllVideoBrowser.data.local.VideoMetadataManager
import com.myAllVideoBrowser.util.AppLogger
import com.myAllVideoBrowser.util.SharedPrefHelper

/**
 * "Download over Wi-Fi only" (on by default).
 *
 * - New downloads started on mobile data wait in the queue until Wi-Fi.
 * - If the phone leaves Wi-Fi mid-download, running downloads are paused,
 *   and they continue automatically once it's back on Wi-Fi.
 */
object WifiOnlyGate {
    private const val SETTLE_MS = 3000L

    private var manager: SystemDownloadManager? = null
    private var prefs: SharedPrefHelper? = null
    private var appContext: Context? = null
    private var registered = false
    private val main = Handler(Looper.getMainLooper())
    private val evaluate = Runnable { onNetworkChanged() }

    @Synchronized
    fun attach(context: Context, manager: SystemDownloadManager, prefs: SharedPrefHelper) {
        this.manager = manager
        this.prefs = prefs
        this.appContext = context.applicationContext
        if (registered) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = schedule()
                override fun onLost(network: Network) = schedule()
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = schedule()
            })
            registered = true
        } catch (e: Throwable) {
            AppLogger.d("WifiOnlyGate: could not watch network: $e")
        }
    }

    /** True if downloads may run right now. */
    fun isAllowedNow(context: Context): Boolean {
        val p = prefs ?: return true
        if (!p.getIsWifiOnly()) return true
        return isOnWifi(context)
    }

    fun isOnWifi(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> true
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> true
                // A VPN hides what's underneath; Android still knows whether it costs data.
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> !cm.isActiveNetworkMetered
                else -> false
            }
        } catch (_: Throwable) {
            true // never block downloads because the check itself failed
        }
    }

    fun onSettingChanged() = schedule()

    /** Called when the user pauses or cancels a download themselves. */
    fun forget(taskId: String) {
        val p = prefs ?: return
        val ids = p.getPausedForWifiIds()
        if (taskId in ids) p.setPausedForWifiIds(ids - taskId)
    }

    fun showWaitingMessage(context: Context) = toast(context, R.string.waiting_for_wifi)

    // Wait a moment after a change: switching between Wi-Fi and mobile data
    // often reports several changes in a row.
    private fun schedule() {
        main.removeCallbacks(evaluate)
        main.postDelayed(evaluate, SETTLE_MS)
    }

    private fun onNetworkChanged() {
        val ctx = appContext ?: return
        val m = manager ?: return
        val p = prefs ?: return
        Thread {
            try {
                if (isAllowedNow(ctx)) {
                    val ids = p.getPausedForWifiIds()
                    if (ids.isNotEmpty()) {
                        AppLogger.d("WifiOnlyGate: back on Wi-Fi, resuming $ids")
                        p.setPausedForWifiIds(emptySet())
                        ids.forEach { id ->
                            VideoMetadataManager.getVideoInfo(id)?.let { m.startDownload(ctx, it) }
                        }
                    }
                    m.checkQueue(ctx)
                } else {
                    val active = m.activeTaskIds()
                    if (active.isNotEmpty()) {
                        AppLogger.d("WifiOnlyGate: left Wi-Fi, pausing $active")
                        p.setPausedForWifiIds(p.getPausedForWifiIds() + active)
                        active.forEach { id ->
                            VideoMetadataManager.getVideoInfo(id)?.let { m.pauseForWifi(ctx, it) }
                        }
                        toast(ctx, R.string.paused_for_wifi)
                    }
                }
            } catch (e: Throwable) {
                AppLogger.d("WifiOnlyGate: $e")
            }
        }.start()
    }

    private fun toast(context: Context, res: Int) {
        main.post {
            try {
                Toast.makeText(context.applicationContext, res, Toast.LENGTH_LONG).show()
            } catch (_: Throwable) {
            }
        }
    }
}
