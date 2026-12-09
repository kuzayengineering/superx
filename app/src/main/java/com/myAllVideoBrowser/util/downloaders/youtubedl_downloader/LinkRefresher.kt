package com.myAllVideoBrowser.util.downloaders.youtubedl_downloader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.myAllVideoBrowser.util.AppLogger
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Gets a fresh video link when the old one has expired.
 *
 * Opens the page the video came from in a hidden browser (sharing the app's
 * cookies, so logins still apply), presses its "play" button, and watches
 * which video addresses the page loads. The one that best matches the old
 * link is returned.
 */
object LinkRefresher {
    private const val TICK_MS = 2000L
    private const val GRACE_AFTER_FIRST_CANDIDATE_MS = 8000L

    /** Blocking: call from a background thread. Returns null if nothing was found. */
    fun findFreshLink(
        context: Context,
        pageUrl: String,
        oldMediaUrl: String,
        userAgent: String?,
        timeoutMs: Long = 75_000L,
    ): String? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Don't call on the main thread" }

        val candidates = CopyOnWriteArrayList<String>()
        val main = Handler(Looper.getMainLooper())
        val clickJs = try {
            context.assets.open("link_refresher_click.js").bufferedReader().use { it.readText() }
        } catch (e: Throwable) {
            AppLogger.d("LinkRefresher: click script missing: $e")
            return null
        }
        var webView: WebView? = null
        var ticks = 0
        val finishedFlag = java.util.concurrent.atomic.AtomicBoolean(false)

        fun addCandidate(url: String) {
            if (LinkMatch.isMediaLink(url, oldMediaUrl) && !candidates.contains(url)) {
                AppLogger.d("LinkRefresher: saw $url")
                candidates.add(url)
            }
        }

        val tick = object : Runnable {
            override fun run() {
                val view = webView ?: return
                if (finishedFlag.get()) return
                ticks++
                view.evaluateJavascript(clickJs) { raw ->
                    try {
                        val json = JSONObject(JSONObject("{\"v\":$raw}").getString("v"))
                        val srcs = json.optJSONArray("srcs")
                        if (srcs != null) for (i in 0 until srcs.length()) addCandidate(srcs.getString(i))
                        val tap = json.optJSONObject("tap")
                        val clicked = json.optString("clicked")
                        if (clicked.isNotEmpty()) AppLogger.d("LinkRefresher: pressed $clicked")
                        // The script already "clicks" in the page. A real tap is also needed
                        // for embedded players (iframes) the script can't reach; avoid it
                        // otherwise, since a second press can pause the video again.
                        if (tap != null && candidates.isEmpty() &&
                            (clicked.startsWith("IFRAME") || ticks % 2 == 0)
                        ) {
                            tapAt(view, tap.optDouble("x").toFloat(), tap.optDouble("y").toFloat())
                        }
                    } catch (_: Throwable) {
                    }
                }
                main.postDelayed(this, TICK_MS)
            }
        }

        main.post {
            try {
                val view = WebView(context.applicationContext)
                webView = view
                configure(view, userAgent)
                val pageHost = hostOf(pageUrl)
                view.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        v: WebView?, request: WebResourceRequest?
                    ): WebResourceResponse? {
                        request?.url?.toString()?.let { addCandidate(it) }
                        return null
                    }

                    override fun shouldOverrideUrlLoading(
                        v: WebView?, request: WebResourceRequest?
                    ): Boolean {
                        // Stay on the video page: ignore ads/pop-ups that try to navigate away.
                        val target = request?.url?.toString() ?: return true
                        if (request.isForMainFrame && hostOf(target) != pageHost) return true
                        return !target.startsWith("http")
                    }

                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                        main.removeCallbacks(tick)
                        main.postDelayed(tick, TICK_MS)
                    }
                }
                view.webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(
                        v: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?
                    ): Boolean = false
                }
                view.loadUrl(pageUrl)
            } catch (e: Throwable) {
                AppLogger.d("LinkRefresher: could not open page: $e")
                finishedFlag.set(true)
            }
        }

        val start = SystemClock.elapsedRealtime()
        var firstCandidateAt = 0L
        var result: String? = null
        try {
            while (!finishedFlag.get() && SystemClock.elapsedRealtime() - start < timeoutMs) {
                Thread.sleep(500)
                if (candidates.isEmpty()) continue
                if (firstCandidateAt == 0L) firstCandidateAt = SystemClock.elapsedRealtime()
                val best = LinkMatch.best(candidates, oldMediaUrl)
                if (best != null && LinkMatch.score(best, oldMediaUrl) >= LinkMatch.STRONG_MATCH) {
                    result = best
                    break
                }
                if (SystemClock.elapsedRealtime() - firstCandidateAt > GRACE_AFTER_FIRST_CANDIDATE_MS) {
                    result = best
                    break
                }
            }
            if (result == null && candidates.isNotEmpty()) result = LinkMatch.best(candidates, oldMediaUrl)
        } catch (_: InterruptedException) {
        } finally {
            finishedFlag.set(true)
            main.post {
                main.removeCallbacks(tick)
                webView?.let {
                    try {
                        it.stopLoading()
                        it.loadUrl("about:blank")
                        it.destroy()
                    } catch (_: Throwable) {
                    }
                }
                webView = null
            }
        }
        AppLogger.d("LinkRefresher: result=$result (from ${candidates.size} candidates)")
        return result
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(view: WebView, userAgent: String?) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true) // pop-ups go to onCreateWindow, which refuses them
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            if (!userAgent.isNullOrBlank()) userAgentString = userAgent
        }
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        // Give the hidden page a phone-sized screen so its buttons have a size and position.
        val w = 1080
        val h = 1920
        view.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, w, h)
        view.onResume()
        view.resumeTimers()
    }

    private fun tapAt(view: WebView, cssX: Float, cssY: Float) {
        try {
            val density = view.resources.displayMetrics.density
            val x = cssX * density
            val y = cssY * density
            val down = SystemClock.uptimeMillis()
            val ev1 = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0)
            val ev2 = MotionEvent.obtain(down, down + 60, MotionEvent.ACTION_UP, x, y, 0)
            view.dispatchTouchEvent(ev1)
            view.dispatchTouchEvent(ev2)
            ev1.recycle()
            ev2.recycle()
        } catch (_: Throwable) {
        }
    }

    private fun hostOf(url: String): String? = try {
        URI(url).host?.lowercase()?.removePrefix("www.")
    } catch (_: Throwable) {
        null
    }
}

/** Pure matching rules: which newly seen link is the fresh copy of the old one. */
object LinkMatch {
    const val STRONG_MATCH = 6

    private fun parts(url: String): Triple<String, String, String>? = try {
        val u = URI(url.trim())
        val host = u.host?.lowercase() ?: ""
        val path = u.rawPath ?: ""
        val file = path.substringAfterLast('/').lowercase()
        Triple(host, path, file)
    } catch (_: Throwable) {
        null
    }

    private fun kindOf(url: String): String {
        val p = (parts(url)?.second ?: url).lowercase()
        return when {
            p.endsWith(".m3u8") || p.contains(".m3u8") || url.contains("m3u8", true) -> "hls"
            p.endsWith(".mpd") || p.contains(".mpd") -> "dash"
            Regex("\\.(mp4|webm|mkv|mov|m4v|flv)(\$|[/?])").containsMatchIn(p) -> "file"
            else -> "other"
        }
    }

    /** Is [url] a video link of the same kind (HLS / DASH / plain file) as [oldUrl]? */
    fun isMediaLink(url: String, oldUrl: String): Boolean {
        if (!url.startsWith("http")) return false
        val k = kindOf(url)
        if (k == "other") return false
        val oldKind = kindOf(oldUrl)
        return oldKind == "other" || k == oldKind
    }

    /**
     * How closely [url] resembles [oldUrl]. Same file name (e.g. "index.m3u8" or
     * "master.m3u8") and same server count most; long random parts of the
     * address (the expiring "ticket") are ignored.
     */
    fun score(url: String, oldUrl: String): Int {
        val a = parts(url) ?: return 0
        val b = parts(oldUrl) ?: return 0
        var s = 0
        if (a.third.isNotEmpty() && a.third == b.third) s += 4
        if (a.first == b.first) s += 2
        else if (a.first.substringAfter('.') == b.first.substringAfter('.')) s += 1
        val segA = a.second.split('/').filter { it.isNotEmpty() && !looksLikeToken(it) }
        val segB = b.second.split('/').filter { it.isNotEmpty() && !looksLikeToken(it) }
        if (segA.isNotEmpty() && segA == segB) s += 2
        else s += segA.intersect(segB.toSet()).size.coerceAtMost(2)
        if (url == oldUrl) s += 1
        // A master playlist lists every quality; prefer it when the old link was one too.
        val masterHint = Regex("master|playlist|manifest", RegexOption.IGNORE_CASE)
        if (masterHint.containsMatchIn(a.third) == masterHint.containsMatchIn(b.third)) s += 1
        return s
    }

    fun best(candidates: List<String>, oldUrl: String): String? =
        candidates.withIndex().maxWithOrNull(
            compareBy<IndexedValue<String>> { score(it.value, oldUrl) }.thenByDescending { it.index }
        )?.value

    private fun looksLikeToken(seg: String): Boolean =
        seg.length >= 16 && seg.count { it.isDigit() } >= 4 ||
                seg.length >= 24 ||
                Regex("^[0-9a-f]{12,}$", RegexOption.IGNORE_CASE).matches(seg)
}
