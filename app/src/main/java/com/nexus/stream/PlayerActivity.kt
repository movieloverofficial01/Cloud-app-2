package com.nexus.stream

import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

class PlayerActivity : AppCompatActivity() {
    private lateinit var player: ExoPlayer
    private var pos = 0L

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val url = intent.getStringExtra("url") ?: run { finish(); return }
        val referer = intent.getStringExtra("referer")
        val rawHeaders = intent.getSerializableExtra("headers") as? Map<*, *>
        val headers = HashMap<String, String>()
        rawHeaders?.forEach { (k, v) ->
            if (k != null && v != null) headers[k.toString()] = v.toString()
        }
        if (!referer.isNullOrBlank()) {
            headers["Referer"] = referer
            headers["Origin"] = referer
        }

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(headers)
            .setUserAgent("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()

        val view = PlayerView(this).apply {
            player = this@PlayerActivity.player
            useController = true
        }
        setContentView(view)

        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.seekTo(pos)
        player.playWhenReady = true
    }

    override fun onPause() {
        super.onPause()
        if (::player.isInitialized) {
            pos = player.currentPosition
            player.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::player.isInitialized) player.release()
    }
}
