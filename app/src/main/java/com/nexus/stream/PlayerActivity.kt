package com.nexus.stream

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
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
import java.util.concurrent.atomic.AtomicBoolean

class PlayerActivity : AppCompatActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var webView: WebView
    private lateinit var overlay: TextView

    private val resolved = AtomicBoolean(false)
    private val visitedUrls = mutableSetOf<String>()
    private var depth = 0
    private var initialHeaders = HashMap<String, String>()
    private var typeHint = ""
    private var triedHlsRetry = false
    private var currentUrl = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val url = intent.getStringExtra("url") ?: run { finish(); return }
        currentUrl = url
        val referer = intent.getStringExtra("referer")
        val rawHeaders = intent.getSerializableExtra("headers") as? Map<*, *>
        typeHint = intent.getStringExtra("typeHint") ?: ""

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
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        webView = WebView(this)
        setupWebView()
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))

        overlay = TextView(this).apply {
            text = "লিংক রিজলভ হচ্ছে... অপেক্ষা করুন\n(স্ক্রিনে ট্যাপ করলে ওয়েবপেজ দেখা যাবে)"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC000000"))
            setPadding(32, 32, 32, 32)
            setOnClickListener { visibility = View.GONE }
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(createDataSourceFactory(initialHeaders)))
            .build()
        playerView.player = player

        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val codeName = error.errorCodeName
                val cause = error.cause?.message ?: error.message
                if (codeName == "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED" && !triedHlsRetry) {
                    triedHlsRetry = true
                    Toast.makeText(this@PlayerActivity, "Retrying as HLS...", Toast.LENGTH_SHORT).show()
                    playDirect(currentUrl, initialHeaders, "m3u8")
                    return
                }
                Toast.makeText(
                    this@PlayerActivity,
                    "Play failed: $codeName - $cause",
                    Toast.LENGTH_LONG
                ).show()
            }
        })

        visitedUrls.add(url)
        lifecycleScope.launch {
            val probed = withContext(Dispatchers.IO) {
                probeAndResolve(url, initialHeaders, typeHint)
            }

            if (probed.isMedia) {
                onMediaResolved(probed.url, HashMap())
            } else {
                val refererForNext = probed.url
                val nextHeaders = HashMap(initialHeaders)
                nextHeaders["Referer"] = refererForNext
                startWebViewResolver(probed.url, nextHeaders)
            }
        }

        Handler(Looper.getMainLooper()).postDelayed({
            if (!resolved.get()) {
                Toast.makeText(
                    this,
                    "লিংক পাওয়া যাচ্ছে না। স্ক্রিনে ট্যাপ করে পেজটি দেখুন।",
                    Toast.LENGTH_LONG
                ).show()
            }
        }, 45000L)
    }

    private fun createDataSourceFactory(headers: Map<String, String>): DefaultHttpDataSource.Factory {
        return DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20000)
            .setReadTimeoutMs(20000)
    }

    private data class ProbeResult(
        val url: String,
        val typeHint: String,
        val isMedia: Boolean
    )

    private fun probeAndResolve(initialUrl: String, headers: Map<String, String>, hint: String): ProbeResult {
        var url = initialUrl
        var localHint = hint
        val localHeaders = HashMap(headers)
        if (!localHeaders.containsKey("Referer")) localHeaders["Referer"] = initialUrl

        for (hop in 0..4) {
            try {
                val reqBuilder = Request.Builder().url(url).header("Range", "bytes=0-4096")
                localHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
                App.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val finalUrl = resp.request.url.toString()
                    val contentType = (resp.header("Content-Type") ?: "").lowercase()
                    val bytes = resp.body?.bytes() ?: ByteArray(0)
                    val text = String(bytes, Charsets.UTF_8)

                    if (text.trimStart().startsWith("#EXTM3U") ||
                        contentType.contains("mpegurl") ||
                        finalUrl.lowercase().contains(".m3u8") ||
                        contentType.contains("video/") ||
                        contentType.contains("octet-stream") ||
                        contentType.contains("matroska")
                    ) {
                        val detected = if (text.trimStart().startsWith("#EXTM3U") || contentType.contains("mpegurl") || finalUrl.lowercase().contains(".m3u8")) "m3u8" else "video"
                        return ProbeResult(finalUrl, detected, true)
                    }

                    if (text.contains("<MPD", true) || contentType.contains("dash+xml")) {
                        return ProbeResult(finalUrl, "dash", true)
                    }

                    if (text.contains("<html", true) || text.contains("<!doctype", true) || text.contains("<script", true)) {
                        val allUrls = extractUrlsFromHtml(text, finalUrl)
                        val media = allUrls.firstOrNull { isMediaUrl(it) }
                        if (media != null) {
                            val h = if (media.lowercase().contains(".m3u8")) "m3u8" else "video"
                            return ProbeResult(media, h, true)
                        }
                        val nextPage = allUrls.firstOrNull { isNextPageUrl(it) && it != url && !visitedUrls.contains(it) }
                        if (nextPage != null && hop < 3) {
                            visitedUrls.add(nextPage)
                            url = nextPage
                            localHeaders["Referer"] = finalUrl
                            continue
                        }
                        return ProbeResult(finalUrl, "html", false)
                    }
                }
            } catch (_: Throwable) {}
            break
        }
        return ProbeResult(url, "html", false)
    }

    private fun extractUrlsFromHtml(html: String, baseUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        val regex = Regex("""https?://[^\s"'<>\\]+""")
        regex.findAll(html).forEach { m ->
            var u = m.value.trim().trimEnd(',', ';', ')', ']', '}')
            if (u.startsWith("http")) out.add(u)
        }
        // relative urls from href/src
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

    private fun isMediaUrl(u: String): Boolean {
        val l = u.lowercase()
        if (l.endsWith(".js") || l.endsWith(".css") || l.endsWith(".png") || l.endsWith(".jpg") ||
            l.endsWith(".jpeg") || l.endsWith(".gif") || l.endsWith(".svg") || l.endsWith(".ico") ||
            l.endsWith(".woff") || l.endsWith(".woff2") || l.endsWith(".ttf") ||
            l.contains("google-analytics") || l.contains("googletagmanager") || l.contains("doubleclick")
        ) return false
        return l.contains(".m3u8") || l.contains(".mp4") || l.contains(".mkv") || l.contains(".webm") ||
            l.contains(".mov") || l.contains(".mpd") || l.contains("mime=video") ||
            l.contains("type=video") || l.contains("format=m3u8") || l.contains("/hls/")
    }

    private fun isNextPageUrl(u: String): Boolean {
        val l = u.lowercase()
        if (isMediaUrl(u)) return false
        if (l.endsWith(".js") || l.endsWith(".css") || l.endsWith(".png") || l.endsWith(".jpg") ||
            l.endsWith(".svg") || l.endsWith(".ico") || l.endsWith(".woff2")
        ) return false
        val keywords = listOf(
            "hubcloud", "gamerxyt", "hubcdn", "gdf", "gdflix", "filemoon", "stream",
            "drive", "/video/", "/file/", "/watch/", "/embed/", "/download/", "/d/",
            "mdisk", "streamtape", "dood", "voe", "pixeldrain", "workers.dev", "r2.dev"
        )
        return keywords.any { l.contains(it) }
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
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url?.toString()
                if (!u.isNullOrBlank() && isMediaUrl(u)) {
                    val hdrs = HashMap<String, String>()
                    try {
                        request.requestHeaders?.forEach { (k, v) -> hdrs[k] = v }
                    } catch (_: Throwable) {}
                    runOnUiThread {
                        onMediaResolved(u, hdrs)
                    }
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                if (isMediaUrl(u)) {
                    val hdrs = HashMap<String, String>()
                    try {
                        request.requestHeaders?.forEach { (k, v) -> hdrs[k] = v }
                    } catch (_: Throwable) {}
                    onMediaResolved(u, hdrs)
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val current = url ?: return
                visitedUrls.add(current)
                view?.postDelayed({ extractFromWebView(current) }, 1200)
                view?.postDelayed({ extractFromWebView(current) }, 3500)
                view?.postDelayed({ autoClickPlayButton(current) }, 2200)
            }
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
        webView.loadUrl(url, loadHeaders)
    }

    private fun extractFromWebView(currentUrl: String) {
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
              return out.slice(0, 800);
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, ValueCallback { value ->
            if (resolved.get() || value.isNullOrBlank() || value == "null") return@ValueCallback
            try {
                val raw = if (value.startsWith("\"") && value.endsWith("\"")) {
                    value.substring(1, value.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
                } else value
                val arr = JSONArray(raw)
                val urls = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i)
                    if (u.isNotBlank()) urls.add(u)
                }

                val media = urls.firstOrNull { isMediaUrl(it) }
                if (media != null) {
                    onMediaResolved(media, HashMap())
                    return@ValueCallback
                }

                if (depth < 5) {
                    val next = urls.firstOrNull {
                        isNextPageUrl(it) && !visitedUrls.contains(it) && it != currentUrl
                    }
                    if (next != null) {
                        visitedUrls.add(next)
                        depth++
                        val nextHeaders = HashMap(initialHeaders)
                        nextHeaders["Referer"] = currentUrl
                        startWebViewResolver(next, nextHeaders)
                    }
                }
            } catch (_: Throwable) {}
        })
    }

    private fun autoClickPlayButton(currentUrl: String) {
        if (resolved.get()) return
        val js = """
            (function() {
              try {
                var els = document.querySelectorAll('a, button, input[type=button]');
                for (var i = 0; i < els.length; i++) {
                  var el = els[i];
                  var t = ((el.innerText || el.value || '') + ' ' + (el.id || '') + ' ' + (el.className || '')).toLowerCase();
                  if (t.indexOf('download') >= 0 || t.indexOf('watch') >= 0 || t.indexOf('play') >= 0 || t.indexOf('server') >= 0 || t.indexOf('hubcloud') >= 0) {
                    var href = el.href || '';
                    if (!href || href.indexOf('javascript:') === 0 || href === '#' || t.indexOf('download') >= 0) {
                      el.click();
                      return 'clicked';
                    }
                  }
                }
              } catch(e) {}
              return 'none';
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { _ ->
            if (!resolved.get()) {
                webView.postDelayed({ extractFromWebView(currentUrl) }, 2500)
            }
        }
    }

    private fun onMediaResolved(url: String, capturedHeaders: Map<String, String>) {
        if (!resolved.compareAndSet(false, true)) return

        val merged = HashMap(initialHeaders)
        merged.putAll(capturedHeaders)

        val cookie = try { CookieManager.getInstance().getCookie(url) } catch (_: Throwable) { null }
        if (!cookie.isNullOrBlank() && !merged.containsKey("Cookie")) {
            merged["Cookie"] = cookie
        }

        val currentPage = try { webView.url } catch (_: Throwable) { null }
        if (!currentPage.isNullOrBlank() && !merged.containsKey("Referer")) {
            merged["Referer"] = currentPage
        }

        if (!merged.containsKey("User-Agent")) {
            merged["User-Agent"] =
                "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        }

        val hint = when {
            url.lowercase().contains(".m3u8") -> "m3u8"
            url.lowercase().contains(".mpd") -> "dash"
            else -> "video"
        }

        runOnUiThread {
            try { webView.stopLoading() } catch (_: Throwable) {}
            webView.visibility = View.GONE
            overlay.visibility = View.GONE
            currentUrl = url
            playDirect(url, merged, hint)
        }
    }

    private fun playDirect(url: String, headers: Map<String, String>, hint: String) {
        val dataSourceFactory = createDataSourceFactory(headers)
        val itemBuilder = MediaItem.Builder().setUri(url)
        val lowerUrl = url.lowercase()
        val isHls = hint == "m3u8" || lowerUrl.contains(".m3u8")
        val isDash = hint == "dash" || lowerUrl.contains(".mpd")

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
