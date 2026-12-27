package com.nexus.stream

import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

class PlayerActivity : AppCompatActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private var triedHlsRetry = false
    private var currentUrl: String = ""

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val url = intent.getStringExtra("url") ?: run { finish(); return }
        currentUrl = url
        val referer = intent.getStringExtra("referer")
        val rawHeaders = intent.getSerializableExtra("headers") as? Map<*, *>
        val typeHint = intent.getStringExtra("typeHint") ?: ""

        val headers = HashMap<String, String>()
        rawHeaders?.forEach { (k, v) ->
            if (k != null && v != null) headers[k.toString()] = v.toString()
        }

        if (!referer.isNullOrBlank()) {
            headers["Referer"] = referer
            try {
                val uri = Uri.parse(referer)
                if (uri.scheme != null && uri.host != null) {
                    headers["Origin"] = "${uri.scheme}://${uri.host}"
                }
            } catch (_: Throwable) {}
        }

        if (!headers.containsKey("User-Agent")) {
            headers["User-Agent"] =
                "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        }

        val dataSourceFactory = OkHttpDataSource.Factory(App.httpClient)
            .setDefaultRequestProperties(headers)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()

        view = PlayerView(this).apply {
            player = this@PlayerActivity.player
            useController = true
        }
        setContentView(view)

        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val codeName = error.errorCodeName
                val cause = error.cause?.message ?: error.message

                if (codeName == "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED" && !triedHlsRetry) {
                    triedHlsRetry = true
                    Toast.makeText(this@PlayerActivity, "Retrying as HLS...", Toast.LENGTH_SHORT).show()
                    playMedia(currentUrl, headers, "m3u8")
                    return
                }

                Toast.makeText(
                    this@PlayerActivity,
                    "Play failed: $codeName - $cause",
                    Toast.LENGTH_LONG
                ).show()
            }
        })

        lifecycleScope.launch {
            val probedUrl = withContext(Dispatchers.IO) {
                probeAndResolve(url, headers, typeHint)
            }
            currentUrl = probedUrl.url
            playMedia(probedUrl.url, headers, probedUrl.typeHint)
        }
    }

    private data class ProbeResult(val url: String, val typeHint: String)

    private fun probeAndResolve(initialUrl: String, headers: Map<String, String>, hint: String): ProbeResult {
        var url = initialUrl
        var typeHint = hint

        try {
            val reqBuilder = Request.Builder().url(url)
                .header("Range", "bytes=0-2048")
            headers.forEach { (k, v) -> reqBuilder.header(k, v) }

            App.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val contentType = (resp.header("Content-Type") ?: "").lowercase()
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                val text = String(bytes, Charsets.UTF_8)

                if (text.trimStart().startsWith("#EXTM3U") ||
                    contentType.contains("mpegurl") ||
                    finalUrl.lowercase().contains(".m3u8") ||
                    url.lowercase().contains(".m3u8")
                ) {
                    return ProbeResult(finalUrl, "m3u8")
                }

                if (text.contains("<MPD", true) || contentType.contains("dash+xml")) {
                    return ProbeResult(finalUrl, "dash")
                }

                if (text.contains("<html", true) || text.contains("<!doctype", true)) {
                    // HTML পেজ হলে ভেতর থেকে আসল ভিডিও/ইফ্রেম লিংক খুঁজি
                    val patterns = listOf(
                        Regex("""window\.location\.(?:replace|href)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                        Regex("""location\.href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                        Regex("""<source[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
                        Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    )
                    for (p in patterns) {
                        val m = p.find(text)
                        if (m != null) {
                            val next = m.groupValues[1]
                            if (next.startsWith("http")) {
                                url = next
                                if (url.lowercase().contains(".m3u8")) typeHint = "m3u8"
                                return probeAndResolve(url, headers, typeHint)
                            }
                        }
                    }
                    return ProbeResult(finalUrl.ifBlank { url }, "html")
                }
            }
        } catch (_: Throwable) {}

        return ProbeResult(url, typeHint)
    }

    private fun playMedia(url: String, headers: Map<String, String>, typeHint: String) {
        if (typeHint == "html") {
            Toast.makeText(
                this,
                "লিংকটি ভিডিও ফাইল নয় (HTML পেজ/Cloudflare ব্লক)। অন্য লিংক ট্রাই করুন।",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val dataSourceFactory = OkHttpDataSource.Factory(App.httpClient)
            .setDefaultRequestProperties(headers)

        val mediaItemBuilder = MediaItem.Builder().setUri(url)
        val lowerUrl = url.lowercase()

        val isHls = typeHint == "m3u8" || lowerUrl.contains(".m3u8")
        val isDash = typeHint == "dash" || lowerUrl.contains(".mpd")

        val mediaSource = when {
            isHls -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                HlsMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(mediaItemBuilder.build())
            }
            isDash -> {
                mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
                DashMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(mediaItemBuilder.build())
            }
            else -> {
                ProgressiveMediaSource.Factory(dataSourceFactory)
                    .createMediaSource(mediaItemBuilder.build())
            }
        }

        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = true
    }

    override fun onPause() {
        super.onPause()
        if (::player.isInitialized) player.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::player.isInitialized) player.release()
    }
}
