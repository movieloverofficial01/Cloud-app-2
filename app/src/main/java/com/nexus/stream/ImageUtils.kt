package com.nexus.stream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

object ImageUtils {
    private val http = OkHttpClient()
    private val cache = ConcurrentHashMap<String, Bitmap>()
    private val colors = intArrayOf(
        0xFFE91E63.toInt(), 0xFF9C27B0.toInt(), 0xFF3F51B5.toInt(),
        0xFF2196F3.toInt(), 0xFF009688.toInt(), 0xFFFF9800.toInt()
    )

    fun load(url: String?, name: String, imageView: ImageView) {
        val fallback = makeLetterBitmap(name)
        imageView.setImageBitmap(fallback)
        if (url.isNullOrBlank()) return

        cache[url]?.let {
            imageView.setImageBitmap(it)
            return
        }

        GlobalScope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0")
                    .build()
                val bytes = http.newCall(req).execute().use { it.body?.bytes() }
                if (bytes != null && bytes.isNotEmpty()) {
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bmp != null) {
                        cache[url] = bmp
                        GlobalScope.launch(Dispatchers.Main) {
                            imageView.setImageBitmap(bmp)
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun makeLetterBitmap(name: String): Bitmap {
        val size = 120
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val color = colors[Math.abs(name.hashCode()) % colors.size]
        canvas.drawColor(color)

        val letter = name.trim().takeIf { it.isNotEmpty() }?.substring(0, 1)?.uppercase() ?: "?"
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            textSize = 64f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }
        val bounds = Rect()
        paint.getTextBounds(letter, 0, letter.length, bounds)
        val y = size / 2f + bounds.height() / 2f - bounds.bottom
        canvas.drawText(letter, size / 2f, y, paint)
        return bmp
    }
}
