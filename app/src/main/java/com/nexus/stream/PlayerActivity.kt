package com.nexus.stream

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

class PlayerActivity : AppCompatActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var webView: WebView
    private lateinit var statusBar: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var showWebBtn: Button

    private val resolved = AtomicBoolean(false)
    private val ignoredUrls = Collections.synchronizedSet(mutableSetOf<String>())
    private val inFlightChecks = Collections.synchronizedSet(mutableSetOf<String>())
    private val visitedUrls = Collections.synchronizedSet(mutableSetOf<String>())
    private val clickedButtons = Collections.synchronizedSet(mutableSetOf<String>())

    private var initialHeaders = HashMap<String, String>()
    private var currentCandidateUrl: String = ""
    private var currentPageUrl: String = ""
    private var depth = 0
    private var webViewVisible = true
    private var isLiveAccepted = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val url = intent.getStringExtra("url") ?: run { finish(); return }
        currentPageUrl = url
        val referer = intent.getStringExtra("referer")
        val rawHeaders = intent.getSerializableExtra("headers") as? Map<*, *>

        rawHeaders?.forEach { (k, v) ->
            if (k != null && v != null) initialHeaders[k.toString()] = v.toString()
        }

        if (!referer.isNullOrBlank()) {
            initialHeaders["Referer"] = referer
            try {
                val uri = Uri.parse(referer)
                if (uri.scheme != null && uri.host != null) {
                    initialHeaders["Origin"] = "${uri.scheme}://${uri.host}"
                }
            } catch (_: Throwable) {}
        }

        if (!initialHeaders.containsKey("User-Agent")) {
            initialHeaders["User-Agent"] =
                "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        }

        val root = FrameLayout(this)

        playerView = PlayerView(this)
        playerView.visibility = View.VISIBLE
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        webView = WebView(this)
        setupWebView()
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))

        // Top status bar
        statusBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#CC101010"))
            setPadding(24, 16, 16, 16)
        }
        statusText = TextView(this).apply {
            text = "লিংক খোঁজা হচ্ছে... পেজ লোড হচ্ছে"
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener { toggleWebView() }
        }
        statusBar.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f))

        showWebBtn = Button(this).apply {
            text = "ওয়েবপেজ"
            textSize = 12f
            setOnClickListener { toggleWebView() }
        }
        statusBar.addView(showWebBtn)
        root.addView(statusBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        setContentView(root)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(createDataSourceFactory(initialHeaders)))
            .build()
        playerView.player = player
        player.volume = 0f

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    val d = player.duration
                    val live = try { player.isCurrentMediaItemLive } catch (_: Throwable) { false }
                    val valid = live || d == C.TIME_UNSET || d > 4000L
                    if (!valid) {
                        rejectCurrentCandidate("১ সেকেন্ডের অ্যাড/প্রিভিউ বাদ দেওয়া হলো")
                    } else {
                        acceptPlayback()
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val codeName = error.errorCodeName
                val cause = error.cause?.message ?: error.message
                rejectCurrentCandidate("Play failed: $codeName - $cause")
            }
        })

        visitedUrls.add(url)
        lifecycleScope.launch {
            val probed = withContext(Dispatchers.IO) {
                probeAndResolve(url, initialHeaders)
            }

            if (probed.valid) {
                tryPlayCandidate(probed.finalUrl, HashMap(initialHeaders), probed.typeHint, "probe")
            } else {
                val pageUrl = probed.finalUrl.ifBlank { url }
                currentPageUrl = pageUrl
                val nextHeaders = HashMap(initialHeaders)
                nextHeaders["Referer"] = pageUrl
                startWebViewResolver(pageUrl, nextHeaders)
            }
        }
    }

    private fun toggleWebView() {
        webViewVisible = !webViewVisible
        webView.visibility = if (webViewVisible) View.VISIBLE else View.GONE
        if (webViewVisible) webView.bringToFront()
        statusBar.bringToFront()
    }

    private fun updateStatus(msg: String) {
        runOnUiThread {
            statusText.text = msg
        }
    }

    private fun createDataSourceFactory(headers: Map<String, String>): DefaultHttpDataSource.Factory {
        return DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20000)
            .setReadTimeoutMs(20000)
    }

    private data class ProbeResult(
        val valid: Boolean,
        val finalUrl: String,
        val typeHint: String,
        val reason: String
    )

    private fun getCookieFor(url: String): String? {
        return try {
            CookieManager.getInstance().getCookie(url)
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildHeadersWithCookie(url: String, base: Map<String, String>): Map<String, String> {
        val h = HashMap(base)
        val cookie = getCookieFor(url)
        if (!cookie.isNullOrBlank() && !h.containsKey("Cookie")) {
            h["Cookie"] = cookie
        }
        return h
    }

    private fun validateCandidate(url: String, baseHeaders: Map<String, String>): ProbeResult {
        if (ignoredUrls.contains(url)) {
            return ProbeResult(false, url, "", "ignored")
        }
        if (isAdLikeUrl(url)) {
            ignoredUrls.add(url)
            return ProbeResult(false, url, "", "ad-like url")
        }

        val h = HashMap(buildHeadersWithCookie(url, baseHeaders))
        if (!h.containsKey("Referer")) {
            h["Referer"] = currentPageUrl.ifBlank { url }
        }
        if (!h.containsKey("User-Agent")) {
            h["User-Agent"] = initialHeaders["User-Agent"] ?: ""
        }

        return try {
            val req = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-8191")
                .apply { h.forEach { (k, v) -> if (v.isNotBlank()) header(k, v) } }
                .build()

            App.httpClient.newCall(req).execute().use { resp ->
                val code = resp.code
                if (code != 200 && code != 206) {
                    return ProbeResult(false, url, "", "HTTP $code")
                }

                val finalUrl = resp.request.url.toString()
                val ct = (resp.header("Content-Type") ?: "").lowercase()
                val contentRange = resp.header("Content-Range")
                val contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L

                var totalSize = contentLength
                if (!contentRange.isNullOrBlank()) {
                    val slash = contentRange.lastIndexOf('/')
                    if (slash >= 0) {
                        totalSize = contentRange.substring(slash + 1).trim().toLongOrNull() ?: totalSize
                    }
                }

                val bytes = resp.body?.bytes() ?: ByteArray(0)
                val text = String(bytes, Charsets.UTF_8)
                val trimmed = text.trimStart()

                // HTML / Cloudflare / error page
                if (trimmed.startsWith("<") || ct.contains("text/html")) {
                    val pageLinks = extractUrlsFromHtml(text, finalUrl)
                    val mediaLink = pageLinks.firstOrNull { isCandidateMediaUrl(it) }
                    if (mediaLink != null && mediaLink != url) {
                        return validateCandidate(mediaLink, h)
                    }
                    return ProbeResult(false, finalUrl, "html", "HTML page")
                }

                // HLS m3u8
                if (trimmed.startsWith("#EXTM3U") || ct.contains("mpegurl") || finalUrl.lowercase().contains(".m3u8")) {
                    if (!trimmed.startsWith("#EXTM3U") && !ct.contains("mpegurl")) {
                        // url looks m3u8 but response not playlist
                        return ProbeResult(false, finalUrl, "m3u8", "not playlist")
                    }
                    if (!isPlaylistUsable(text)) {
                        return ProbeResult(false, finalUrl, "m3u8", "short/1-segment playlist")
                    }
                    return ProbeResult(true, finalUrl, "m3u8", "HLS ok")
                }

                // DASH
                if (text.contains("<MPD", true) || ct.contains("dash+xml")) {
                    return ProbeResult(true, finalUrl, "dash", "DASH ok")
                }

                // Direct video file
                val looksVideo = ct.contains("video/") || ct.contains("matroska") ||
                    ct.contains("octet-stream") || isVideoExt(finalUrl) || isVideoExt(url)

                if (looksVideo) {
                    if (totalSize in 1..1_000_000L) {
                        ignoredUrls.add(url)
                        return ProbeResult(false, finalUrl, "video", "small file (${totalSize}B)")
                    }
                    return ProbeResult(true, finalUrl, "video", "video ok size=$totalSize")
                }

                ProbeResult(false, finalUrl, "", "not media (ct=$ct)")
            }
        } catch (t: Throwable) {
            ProbeResult(false, url, "", "probe err: ${t.message}")
        }
    }

    private fun isPlaylistUsable(m3u8: String): Boolean {
        if (m3u8.contains("#EXT-X-STREAM-INF", true)) return true
        var segCount = 0
        var total = 0.0
        val re = Regex("#EXTINF:\\s*([0-9.]+)")
        re.findAll(m3u8).forEach {
            segCount++
            total += it.groupValues[1].toDoubleOrNull() ?: 0.0
        }
        if (segCount == 0) return false
        if (segCount <= 1 && total <= 5.0) return false
        if (total > 0 && total <= 5.0) return false
        return true
    }

    private fun probeAndResolve(initialUrl: String, baseHeaders: Map<String, String>): ProbeResult {
        var url = initialUrl
        var headers = HashMap(baseHeaders)
        for (hop in 0..4) {
            val res = validateCandidate(url, headers)
            if (res.valid) return res
            if (res.typeHint == "html" && hop < 3) {
                // Try next page link if found (already handled in validate; here maybe follow if finalUrl differs)
                if (res.finalUrl != url && !visitedUrls.contains(res.finalUrl)) {
                    visitedUrls.add(res.finalUrl)
                    headers["Referer"] = url
                    url = res.finalUrl
                    continue
                }
            }
            if (res.finalUrl != url && !visitedUrls.contains(res.finalUrl) && hop < 2) {
                visitedUrls.add(res.finalUrl)
                headers["Referer"] = url
                url = res.finalUrl
                continue
            }
            break
        }
        return ProbeResult(false, url, "html", "needs WebView")
    }

    private fun isAdLikeUrl(u: String): Boolean {
        val l = u.lowercase()
        val bad = listOf(
            "/preview", "/sample", "/teaser", "/trailer", "/promo", "/banner",
            "ad.mp4", "ads.mp4", "/ad/", "doubleclick", "googlesyndication",
            "google-analytics", "googletagmanager", "/pixel", "1s.mp4", "intro.mp4"
        )
        return bad.any { l.contains(it) }
    }

    private fun isVideoExt(u: String): Boolean {
        val l = u.lowercase().substringBefore('?')
        return l.endsWith(".mp4") || l.endsWith(".mkv") || l.endsWith(".webm") ||
            l.endsWith(".mov") || l.endsWith(".avi") || l.endsWith(".m4v")
    }

    private fun isCandidateMediaUrl(u: String): Boolean {
        val l = u.lowercase()
        if (l.startsWith("blob:") || l.startsWith("data:")) return false
        if (l.endsWith(".js") || l.endsWith(".css") || l.endsWith(".png") ||
            l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".gif") ||
            l.endsWith(".svg") || l.endsWith(".ico") || l.endsWith(".woff") ||
            l.endsWith(".woff2") || l.endsWith(".ttf")
        ) return false
        if (isAdLikeUrl(u)) return false
        return l.contains(".m3u8") || l.contains(".mpd") || isVideoExt(l) ||
            l.contains("mime=video") || l.contains("type=video") ||
            l.contains("format=m3u8") || l.contains("/hls/") ||
            l.contains("cloudflarestorage") || l.contains(".r2.dev") ||
            l.contains(".workers.dev") && (l.contains("video") || l.contains(".mp4") || l.contains(".m3u8"))
    }

    private fun extractUrlsFromHtml(html: String, baseUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        val regex = Regex("""https?://[^\s"'<>\\]+""")
        regex.findAll(html).forEach { m ->
            var u = m.value.trim().trimEnd(',', ';', ')', ']', '}')
            if (u.startsWith("http")) out.add(u)
        }
        val attrRegex = Regex("""(?:href|src|data-src|file)\s*[:=]\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        attrRegex.findAll(html).forEach { m ->
            var u = m.groupValues[1].trim()
            if (u.startsWith("//")) u = "https:$u"
            else if (u.startsWith("/")) {
                try {
                    val b = Uri.parse(baseUrl)
                    u = "${b.scheme}://${b.host}$u"
                } catch (_: Throwable) {}
            }
            if (u.startsWith("http")) out.add(u)
        }
        return out.toList()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.userAgentString = initialHeaders["User-Agent"] ?: s.userAgentString
        s.loadWithOverviewMode = true
        s.useWideViewPort = true

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webChromeClient = WebChromeClient()

        webView.setDownloadListener { url, userAgent, _, mimetype, _ ->
            if (url == null) return@setDownloadListener
            if (isCandidateMediaUrl(url) || (mimetype ?: "").contains("video", true)) {
                val hdrs = HashMap(initialHeaders)
                if (!userAgent.isNullOrBlank()) hdrs["User-Agent"] = userAgent
                lifecycleScope.launch {
                    val check = withContext(Dispatchers.IO) { validateCandidate(url, hdrs) }
                    if (check.valid) {
                        tryPlayCandidate(check.finalUrl, hdrs, check.typeHint, "download-listener")
                    }
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url?.toString()
                if (!u.isNullOrBlank() && isCandidateMediaUrl(u)) {
                    val hdrs = HashMap<String, String>()
                    try {
                        request.requestHeaders?.forEach { (k, v) -> hdrs[k] = v }
                    } catch (_: Throwable) {}

                    if (inFlightChecks.add(u) && !resolved.get()) {
                        lifecycleScope.launch {
                            try {
                                val check = withContext(Dispatchers.IO) {
                                    validateCandidate(u, mergeHeaders(hdrs))
                                }
                                if (check.valid) {
                                    tryPlayCandidate(check.finalUrl, mergeHeaders(hdrs), check.typeHint, "intercept")
                                } else {
                                    updateStatus("লিংক বাতিল: ${check.reason}")
                                }
                            } finally {
                                inFlightChecks.remove(u)
                            }
                        }
                    }
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                if (isCandidateMediaUrl(u)) {
                    val hdrs = HashMap<String, String>()
                    try {
                        request.requestHeaders?.forEach { (k, v) -> hdrs[k] = v }
                    } catch (_: Throwable) {}
                    lifecycleScope.launch {
                        val check = withContext(Dispatchers.IO) { validateCandidate(u, mergeHeaders(hdrs)) }
                        if (check.valid) {
                            tryPlayCandidate(check.finalUrl, mergeHeaders(hdrs), check.typeHint, "override")
                        }
                    }
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val page = url ?: return
                currentPageUrl = page
                visitedUrls.add(page)
                clickedButtons.clear()
                updateStatus("পেজ লোড হয়েছে: ${hostOf(page)} — লিংক/বাটন খোঁজা হচ্ছে...")

                view?.postDelayed({ autoClickNextButton(page, 0) }, 1800)
                view?.postDelayed({ extractFromWebView(page) }, 2500)
                view?.postDelayed({ autoClickNextButton(page, 1) }, 4200)
                view?.postDelayed({ extractFromWebView(page) }, 5500)
                view?.postDelayed({ autoClickNextButton(page, 2) }, 8000)
                view?.postDelayed({ extractFromWebView(page) }, 10500)
            }
        }
    }

    private fun mergeHeaders(extra: Map<String, String>): Map<String, String> {
        val merged = HashMap(initialHeaders)
        merged.putAll(extra)
        return merged
    }

    private fun hostOf(url: String): String {
        return try {
            val u = Uri.parse(url)
            val host = u.host ?: return url.take(40)
            val path = u.path ?: ""
            val p = if (path.length > 25) path.substring(0, 25) + "..." else path
            "$host$p"
        } catch (_: Throwable) {
            url.take(40)
        }
    }

    private fun startWebViewResolver(url: String, headers: Map<String, String>) {
        if (resolved.get()) return
        val loadHeaders = HashMap<String, String>()
        headers.forEach { (k, v) ->
            if (k.equals("Referer", true) || k.equals("User-Agent", true) || k.equals("Origin", true)) {
                loadHeaders[k] = v
            }
        }
        updateStatus("ওয়েবপেজ লোড হচ্ছে: ${hostOf(url)}")
        webView.visibility = View.VISIBLE
        webView.bringToFront()
        statusBar.bringToFront()
        webView.loadUrl(url, loadHeaders)
    }

    private fun extractFromWebView(pageUrl: String) {
        if (resolved.get()) return
        val js = """
            (function() {
              var out = [];
              function add(u) {
                if (!u) return;
                u = String(u).trim();
                if (u.startsWith('//')) u = location.protocol + u;
                else if (u.startsWith('/')) u = location.origin + u;
                if (u.startsWith('http')) out.push(u);
              }
              try {
                document.querySelectorAll('video, source, audio').forEach(function(e) {
                  add(e.src); add(e.currentSrc); add(e.getAttribute('data-src'));
                });
                document.querySelectorAll('iframe').forEach(function(e) { add(e.src); });
                document.querySelectorAll('a').forEach(function(e) { add(e.href); });
                performance.getEntriesByType('resource').forEach(function(r) { add(r.name); });
                var html = document.documentElement ? document.documentElement.innerHTML : '';
                var re = /https?:\/\/[^\s"'<>\\]+/g;
                var m;
                while ((m = re.exec(html)) !== null) { add(m[0]); }
              } catch(e) {}
              return out.slice(0, 1000);
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { value ->
            if (resolved.get() || value.isNullOrBlank() || value == "null") return@evaluateJavascript
            try {
                val raw = if (value.startsWith("\"") && value.endsWith("\"")) {
                    value.substring(1, value.length - 1)
                        .replace("\\\"", "\"")
                        .replace("\\\\", "\\")
                        .replace("\\u003c", "<")
                        .replace("\\u003e", ">")
                        .replace("\\u0026", "&")
                } else value

                val arr = JSONArray(raw)
                val urls = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i)
                    if (u.isNotBlank()) urls.add(u)
                }

                val candidates = urls.filter { isCandidateMediaUrl(it) && !ignoredUrls.contains(it) }
                lifecycleScope.launch {
                    for (cand in candidates) {
                        if (resolved.get()) break
                        val check = withContext(Dispatchers.IO) { validateCandidate(cand, initialHeaders) }
                        if (check.valid) {
                            tryPlayCandidate(check.finalUrl, HashMap(initialHeaders), check.typeHint, "dom-extract")
                            return@launch
                        }
                    }

                    if (depth < 5 && !resolved.get()) {
                        val next = urls.firstOrNull {
                            isNextPageUrl(it) && !visitedUrls.contains(it) && it != pageUrl
                        }
                        if (next != null) {
                            visitedUrls.add(next)
                            depth++
                            val nextHeaders = HashMap(initialHeaders)
                            nextHeaders["Referer"] = pageUrl
                            startWebViewResolver(next, nextHeaders)
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun isNextPageUrl(u: String): Boolean {
        val l = u.lowercase()
        if (isCandidateMediaUrl(u)) return false
        if (l.endsWith(".js") || l.endsWith(".css") || l.endsWith(".png") ||
            l.endsWith(".jpg") || l.endsWith(".svg") || l.endsWith(".ico") ||
            l.endsWith(".woff2")
        ) return false
        val keywords = listOf(
            "hubcloud", "gamerxyt", "hubcdn", "gdf", "gdflix", "filemoon", "stream",
            "drive", "/video/", "/file/", "/watch/", "/embed/", "/download/", "/d/",
            "mdisk", "streamtape", "dood", "voe", "pixeldrain", "workers.dev", "r2.dev",
            "cloudflarestorage", "instant", "dl."
        )
        return keywords.any { l.contains(it) }
    }

    private fun autoClickNextButton(pageUrl: String, step: Int) {
        if (resolved.get()) return
        val js = """
            (function() {
              var keywords = ['fsl server', '10gbps', '10 gbps', 'direct download', 'download', 'generate', 'watch', 'play', 'stream', 'server'];
              var els = document.querySelectorAll('a, button, input[type=button], input[type=submit]');
              for (var i = 0; i < els.length; i++) {
                var el = els[i];
                var rect = el.getBoundingClientRect();
                if (rect.width === 0 && rect.height === 0) continue;
                var t = ((el.innerText || el.value || '') + ' ' + (el.id || '') + ' ' + (el.className || '')).toLowerCase();
                if (t.indexOf('google') >= 0 || t.indexOf('facebook') >= 0 || t.indexOf('telegram') >= 0) continue;
                for (var k = 0; k < keywords.length; k++) {
                  if (t.indexOf(keywords[k]) >= 0) {
                    var key = keywords[k] + '|' + (el.href || el.innerText || el.value || i);
                    try {
                      if (el.dataset && el.dataset.nxClicked === '1') continue;
                      el.dataset.nxClicked = '1';
                    } catch(e) {}
                    try { el.scrollIntoView({block:'center'}); } catch(e) {}
                    el.click();
                    return 'clicked:' + keywords[k] + '|' + key;
                  }
                }
              }
              return 'none';
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { res ->
            if (!resolved.get()) {
                val r = res?.replace("\"", "") ?: ""
                if (r.startsWith("clicked:")) {
                    updateStatus("বাটন ক্লিক: ${r.take(40)} — অপেক্ষা...")
                    webView.postDelayed({ extractFromWebView(pageUrl) }, 2200)
                    webView.postDelayed({ autoClickNextButton(pageUrl, step + 1) }, 4500)
                } else {
                    extractFromWebView(pageUrl)
                }
            }
        }
    }

    private fun tryPlayCandidate(url: String, headers: Map<String, String>, typeHint: String, source: String) {
        if (ignoredUrls.contains(url)) return
        if (!resolved.compareAndSet(false, true)) return

        currentCandidateUrl = url
        updateStatus("ভিডিও যাচাই হচ্ছে ($source): ${hostOf(url)}")

        val merged = HashMap(buildHeadersWithCookie(url, mergeHeaders(headers)))
        if (!merged.containsKey("Referer")) {
            merged["Referer"] = currentPageUrl.ifBlank { url }
        }
        val pageCookie = getCookieFor(currentPageUrl)
        if (!pageCookie.isNullOrBlank()) {
            val existing = merged["Cookie"]
            merged["Cookie"] = if (existing.isNullOrBlank()) pageCookie else "$existing; $pageCookie"
        }

        runOnUiThread {
            try {
                player.stop()
                player.clearMediaItems()
            } catch (_: Throwable) {}

            player.volume = 0f
            isLiveAccepted = false

            val dataSourceFactory = createDataSourceFactory(merged)
            val itemBuilder = MediaItem.Builder().setUri(url)
            val lower = url.lowercase()
            val isHls = typeHint == "m3u8" || lower.contains(".m3u8")
            val isDash = typeHint == "dash" || lower.contains(".mpd")

            val mediaSource = when {
                isHls -> {
                    itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                    HlsMediaSource.Factory(dataSourceFactory).createMediaSource(itemBuilder.build())
                }
                isDash -> {
                    itemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
                    DashMediaSource.Factory(dataSourceFactory).createMediaSource(itemBuilder.build())
                }
                else -> {
                    ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(itemBuilder.build())
                }
            }

            player.setMediaSource(mediaSource)
            player.prepare()
            player.playWhenReady = true
        }
    }

    private fun acceptPlayback() {
        isLiveAccepted = true
        runOnUiThread {
            player.volume = 1f
            playerView.bringToFront()
            webView.visibility = View.GONE
            webViewVisible = false
            statusText.text = "চলছে: ${hostOf(currentCandidateUrl)}"
            statusBar.postDelayed({
                if (player.isPlaying) statusBar.visibility = View.GONE
            }, 3000)
        }
    }

    private fun rejectCurrentCandidate(reason: String) {
        val badUrl = currentCandidateUrl
        if (badUrl.isNotBlank()) ignoredUrls.add(badUrl)

        runOnUiThread {
            try {
                player.stop()
                player.clearMediaItems()
            } catch (_: Throwable) {}
            player.volume = 0f
        }

        resolved.set(false)
        updateStatus("লিংক বাতিল ($reason)। পরের লিংক খোঁজা হচ্ছে...")

        Handler(Looper.getMainLooper()).postDelayed({
            if (resolved.get()) return@postDelayed
            webView.visibility = View.VISIBLE
            webView.bringToFront()
            statusBar.visibility = View.VISIBLE
            statusBar.bringToFront()
            webViewVisible = true
            val page = currentPageUrl
            if (page.isNotBlank()) {
                autoClickNextButton(page, 3)
                extractFromWebView(page)
            }
        }, 700L)
    }

    override fun onPause() {
        super.onPause()
        if (::player.isInitialized) player.pause()
        try { webView.onPause() } catch (_: Throwable) {}
    }

    override fun onResume() {
        super.onResume()
        try { webView.onResume() } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::player.isInitialized) player.release()
        try {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        } catch (_: Throwable) {}
    }
}
