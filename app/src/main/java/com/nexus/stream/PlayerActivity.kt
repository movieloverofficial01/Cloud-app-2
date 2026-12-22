package com.nexus.stream

import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

class PlayerActivity : AppCompatActivity() {
    private lateinit var player: ExoPlayer
    private var pos = 0L

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val url = intent.getStringExtra("url") ?: run { finish(); return }
        player = ExoPlayer.Builder(this).build()

        val view = PlayerView(this).apply {
            player = this@PlayerActivity.player
        }
        setContentView(view)

        // ভিডিও URL
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.seekTo(pos)
        player.playWhenReady = true
    }

    override fun onPause() {
        super.onPause()
        pos = player.currentPosition
        player.pause()
    }
    override fun onResume() { super.onResume() }
    override fun onDestroy() { super.onDestroy(); player.release() }
}
