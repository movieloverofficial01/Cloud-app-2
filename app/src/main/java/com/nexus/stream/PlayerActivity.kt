package com.nexus.stream

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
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
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

class PlayerActivity : AppCompatActivity() {
    private data class SourceItem(
        val url: String,
        var name: String,
        val referer: String?,
        val headers: HashMap<String, String>,
        var typeHint: String
    )

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var webView: WebView
    private lateinit var root: FrameLayout

    // Controls
    private lateinit var controlsOverlay: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var centerBar: LinearLayout
    private lateinit var rewindBtn: LinearLayout
    private lateinit var playPauseBtn: TextView
    private lateinit var centerSpinner: ProgressBar
    private lateinit var forwardBtn: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var posText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var durText: TextView
    private lateinit var lockBtn: LinearLayout
    private lateinit var resizeBtn: LinearLayout
    private lateinit var sourceBtn: LinearLayout
    private lateinit var lockLabel: TextView

    // Sources/Subtitles panel
    private lateinit var sourcesPanel: LinearLayout
    private lateinit var sourcesListLayout: LinearLayout
    private lateinit var subtitlesListLayout: LinearLayout
    private lateinit var applyBtn: TextView
    private lateinit var cancelBtn: TextView
    private var pendingSourceIndex: Int = 0
    private var selectedSubtitle: String = "No Subtitles"

    // Resolving overlay
    private lateinit var resolvingOverlay: LinearLayout
    private lateinit var resolvingText: TextView
    private lateinit var webToggleBtn: Button

    private val sources = mutableListOf<SourceItem>()
    private var currentSourceIndex = 0
    private var movieTitle = ""

    private val resolvedFlag = AtomicBoolean(false)
    private val ignoredUrls = Collections.synchronizedSet(mutableSetOf<String>())
    private val inFlightChecks = Collections.synchronizedSet(mutableSetOf<String>())
    private val visitedUrls = Collections.synchronizedSet(mutableSetOf<String>())

    private var currentCandidateUrl = ""
    private var currentPageUrl = ""
    private var depth = 0
    private var controlsLocked = false
    private var controlsVisible = true
    private var triedHlsRetry = false
    private var webViewVisible = false
    private var resolvingActive = false
    private var resolveJob: Job? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable {
        if (player.isPlaying && !controlsLocked && !resolvingActive) {
            setControlsVisible(false)
        }
    }
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateSeekUI()
            uiHandler.postDelayed(this, 500L)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun formatTime(ms: Long): String {
        if (ms <= 0 || ms == C.TIME_UNSET) return "00:00"
        val totalSec = (ms / 1000L).toInt()
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        movieTitle = intent.getStringExtra("title") ?: ""
        val initialUrl = intent.getStringExtra("url") ?: run { finish(); return }
        val initialReferer = intent.getStringExtra("referer")
        val initialHint = intent.getStringExtra("typeHint") ?: ""
        val rawHeaders = intent.getSerializableExtra("headers") as? Map<*, *>

        val baseHeaders = HashMap<String, String>()
        rawHeaders?.forEach { (k, v) ->
            if (k != null && v != null) baseHeaders[k.toString()] = v.toString()
        }
        if (!initialReferer.isNullOrBlank()) {
            baseHeaders["Referer"] = initialReferer
            try {
                val uri = Uri.parse(initialReferer)
                if (uri.scheme != null && uri.host != null) {
                    baseHeaders["Origin"] = "${uri.scheme}://${uri.host}"
                }
            } catch (_: Throwable) {}
        }
        if (!baseHeaders.containsKey("User-Agent")) {
            baseHeaders["User-Agent"] =
                "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        }

        val urls = intent.getStringArrayListExtra("sourceUrls")
        val names = intent.getStringArrayListExtra("sourceNames")
        val referers = intent.getStringArrayListExtra("sourceReferers")
        val hints = intent.getStringArrayListExtra("sourceHints")
        val headersList = intent.getSerializableExtra("sourceHeadersList") as? ArrayList<HashMap<String, String>>

        if (!urls.isNullOrEmpty()) {
            for (i in urls.indices) {
                val h = headersList?.getOrNull(i) ?: HashMap(baseHeaders)
                val fullH = HashMap(baseHeaders)
                fullH.putAll(h)
                val ref = referers?.getOrNull(i)?.takeIf { it.isNotBlank() } ?: initialReferer
                if (!ref.isNullOrBlank()) fullH["Referer"] = ref
                val nm = names?.getOrNull(i)?.ifBlank { "Source ${i + 1}" } ?: "Source ${i + 1}"
                val hint = hints?.getOrNull(i)?.ifBlank { "video" } ?: "video"
                sources.add(SourceItem(urls[i], nm, ref, fullH, hint))
            }
        } else {
            sources.add(
                SourceItem(
                    url = initialUrl,
                    name = "Default",
                    referer = initialReferer,
                    headers = baseHeaders,
                    typeHint = initialHint.ifBlank { "video" }
                )
            )
        }

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        playerView = PlayerView(this).apply {
            useController = false
            setShutterBackgroundColor(Color.BLACK)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        webView = WebView(this)
        webView.visibility = View.GONE
        setupWebView()
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))

        buildResolvingOverlay()
        buildPlayerControls()
        buildSourcesPanel()

        setContentView(root)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(createDataSourceFactory(baseHeaders)))
            .build()
        playerView.player = player

        setupPlayerListener()

        // root click toggles controls
        root.setOnClickListener {
            if (controlsLocked) return@setOnClickListener
            if (sourcesPanel.visibility == View.VISIBLE) return@setOnClickListener
            setControlsVisible(!controlsVisible)
        }

        uiHandler.post(progressRunnable)

        currentPageUrl = initialUrl
        visitedUrls.add(initialUrl)
        startSource(0)
    }

    private fun createDataSourceFactory(headers: Map<String, String>): DefaultHttpDataSource.Factory {
        return DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20000)
            .setReadTimeoutMs(20000)
    }

    private fun buildResolvingOverlay() {
        resolvingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#CC000000"))
            visibility = View.GONE
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#4B7BFF"))
        }
        resolvingOverlay.addView(spinner, LinearLayout.LayoutParams(dp(48), dp(48)))

        resolvingText = TextView(this).apply {
            text = "লিংক খোঁজা হচ্ছে... অপেক্ষা করুন"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(8))
        }
        resolvingOverlay.addView(resolvingText)

        webToggleBtn = Button(this).apply {
            text = "ওয়েবপেজ দেখুন"
            setOnClickListener {
                webViewVisible = !webViewVisible
                webView.visibility = if (webViewVisible) View.VISIBLE else View.GONE
                if (webViewVisible) webView.bringToFront()
                resolvingOverlay.bringToFront()
                webToggleBtn.text = if (webViewVisible) "ওয়েবপেজ লুকান" else "ওয়েবপেজ দেখুন"
            }
        }
        resolvingOverlay.addView(webToggleBtn)

        root.addView(resolvingOverlay, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildPlayerControls() {
        controlsOverlay = FrameLayout(this)
        root.addView(controlsOverlay, FrameLayout.LayoutParams(-1, -1))

        // Top bar
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#66000000"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        topBar.addView(TextView(this).apply {
            text = "←"
            textSize = 26f
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(14), 0)
            setOnClickListener { finish() }
        })
        titleText = TextView(this).apply {
            text = movieTitle
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        topBar.addView(titleText, LinearLayout.LayoutParams(0, -2, 1f))
        // spacer to balance back arrow
        topBar.addView(View(this), LinearLayout.LayoutParams(dp(36), dp(1)))

        controlsOverlay.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Center controls
        centerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        rewindBtn = buildCircleControl("↺", "10").apply {
            setOnClickListener { seekBy(-10_000L) }
        }
        centerBar.addView(rewindBtn, LinearLayout.LayoutParams(dp(86), dp(86)).apply {
            rightMargin = dp(28)
        })

        val playContainer = FrameLayout(this)
        playPauseBtn = TextView(this).apply {
            text = "▶"
            textSize = 32f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(Color.parseColor("#33000000"))
            }
            setOnClickListener { togglePlayPause() }
        }
        playContainer.addView(playPauseBtn, FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER))

        centerSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#4B7BFF"))
            visibility = View.GONE
        }
        playContainer.addView(centerSpinner, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        centerBar.addView(playContainer)

        forwardBtn = buildCircleControl("↻", "10").apply {
            setOnClickListener { seekBy(10_000L) }
        }
        centerBar.addView(forwardBtn, LinearLayout.LayoutParams(dp(86), dp(86)).apply {
            leftMargin = dp(28)
        })

        controlsOverlay.addView(centerBar, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // Bottom bar
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#66000000"))
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        posText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, 0, dp(10), 0)
        }
        seekBar = SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = player.duration
                        if (dur > 0) {
                            val pos = (dur * progress / 1000L)
                            posText.text = formatTime(pos)
                        }
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val dur = player.duration
                    if (dur > 0 && sb != null) {
                        val pos = (dur * sb.progress / 1000L)
                        player.seekTo(pos)
                    }
                }
            })
        }
        seekRow.addView(posText)
        seekRow.addView(seekBar, LinearLayout.LayoutParams(0, -2, 1f))
        durText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(10), 0, 0, 0)
        }
        seekRow.addView(durText)
        bottomBar.addView(seekRow)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }

        lockBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                controlsLocked = !controlsLocked
                lockLabel.text = if (controlsLocked) "🔒 Locked" else "🔓 Lock"
                if (controlsLocked) setControlsVisible(false)
            }
        }
        lockBtn.addView(TextView(this).apply {
            text = "🔓"
            textSize = 18f
            setTextColor(Color.WHITE)
        })
        lockLabel = TextView(this).apply {
            text = "Lock"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(6), 0, 0, 0)
        }
        lockBtn.addView(lockLabel)
        actionRow.addView(lockBtn, LinearLayout.LayoutParams(0, -2, 1f))

        resizeBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { cycleResizeMode() }
        }
        resizeBtn.addView(TextView(this).apply {
            text = "⛶"
            textSize = 18f
            setTextColor(Color.WHITE)
        })
        resizeBtn.addView(TextView(this).apply {
            text = " Resize"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(6), 0, 0, 0)
        })
        actionRow.addView(resizeBtn, LinearLayout.LayoutParams(0, -2, 1f))

        sourceBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { openSourcesPanel() }
        }
        sourceBtn.addView(TextView(this).apply {
            text = "☰"
            textSize = 18f
            setTextColor(Color.WHITE)
        })
        sourceBtn.addView(TextView(this).apply {
            text = " Source"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(6), 0, 0, 0)
        })
        actionRow.addView(sourceBtn, LinearLayout.LayoutParams(0, -2, 1f))

        bottomBar.addView(actionRow)
        controlsOverlay.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    }

    private fun buildCircleControl(symbol: String, label: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(TextView(this@PlayerActivity).apply {
                text = symbol
                textSize = 32f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            })
            addView(TextView(this@PlayerActivity).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
            })
        }
    }

    private fun buildSourcesPanel() {
        sourcesPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F2050505"))
            visibility = View.GONE
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(18))
        }
        headerRow.addView(TextView(this).apply {
            text = "←"
            textSize = 26f
            setTextColor(Color.WHITE)
            setPadding(0, 0, dp(24), 0)
            setOnClickListener { closeSourcesPanel() }
        })

        val leftHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        leftHeader.addView(TextView(this).apply {
            text = "Sources"
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        leftHeader.addView(TextView(this).apply {
            text = "   Profile 1   ⚙"
            textSize = 14f
            setTextColor(Color.parseColor("#CCCCCC"))
        })
        headerRow.addView(leftHeader, LinearLayout.LayoutParams(0, -2, 1f))

        val rightHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rightHeader.addView(TextView(this).apply {
            text = "Subtitles"
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        rightHeader.addView(TextView(this).apply {
            text = "   Auto   ⚙"
            textSize = 14f
            setTextColor(Color.parseColor("#CCCCCC"))
        })
        headerRow.addView(rightHeader, LinearLayout.LayoutParams(0, -2, 1f))

        sourcesPanel.addView(headerRow)

        val bodyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val leftScroll = ScrollView(this)
        sourcesListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        leftScroll.addView(sourcesListLayout)
        bodyRow.addView(leftScroll, LinearLayout.LayoutParams(0, 0, 1f).apply {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        })

        val rightScroll = ScrollView(this)
        subtitlesListLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        rightScroll.addView(subtitlesListLayout)
        bodyRow.addView(rightScroll, LinearLayout.LayoutParams(0, 0, 1f).apply {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        })

        sourcesPanel.addView(bodyRow, LinearLayout.LayoutParams(-1, 0, 1f))

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }

        cancelBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#222222"))
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener { closeSourcesPanel() }
        }
        footer.addView(cancelBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })

        applyBtn = TextView(this).apply {
            text = "Apply"
            setTextColor(Color.BLACK)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(24), dp(10), dp(24), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener {
                if (pendingSourceIndex in sources.indices) {
                    startSource(pendingSourceIndex)
                }
                closeSourcesPanel()
            }
        }
        footer.addView(applyBtn)

        sourcesPanel.addView(footer)

        root.addView(sourcesPanel, FrameLayout.LayoutParams(-1, -1))
    }

    private fun openSourcesPanel() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        pendingSourceIndex = currentSourceIndex
        selectedSubtitle = "No Subtitles"
        refreshSourcesPanel()
        sourcesPanel.visibility = View.VISIBLE
        sourcesPanel.bringToFront()
    }

    private fun closeSourcesPanel() {
        sourcesPanel.visibility = View.GONE
        scheduleHideControls()
    }

    private fun refreshSourcesPanel() {
        sourcesListLayout.removeAllViews()
        for (i in sources.indices) {
            val s = sources[i]
            val isSelected = i == pendingSourceIndex
            val tv = TextView(this).apply {
                text = (if (isSelected) "✓   " else "      ") + s.name
                setTextColor(if (isSelected) Color.WHITE else Color.parseColor("#AAAAAA"))
                textSize = 16f
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener {
                    pendingSourceIndex = i
                    refreshSourcesPanel()
                }
            }
            sourcesListLayout.addView(tv)
        }

        subtitlesListLayout.removeAllViews()
        val subs = listOf("No Subtitles", "Load from file", "Load from Internet", "Load first available")
        for ((idx, sub) in subs.withIndex()) {
            val isSelected = sub == selectedSubtitle
            val prefix = when {
                isSelected -> "✓   "
                idx == 0 -> "      "
                else -> "+   "
            }
            val tv = TextView(this).apply {
                text = prefix + sub
                setTextColor(if (isSelected) Color.WHITE else Color.parseColor("#AAAAAA"))
                textSize = 16f
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener {
                    if (idx == 0) {
                        selectedSubtitle = sub
                    } else {
                        selectedSubtitle = "No Subtitles"
                        Toast.makeText(this@PlayerActivity, "সাবটাইটেল ফাইল এখনো সাপোর্টেড নয়", Toast.LENGTH_SHORT).show()
                    }
                    refreshSourcesPanel()
                }
            }
            subtitlesListLayout.addView(tv)
        }
    }

    private fun cycleResizeMode() {
        val modes = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT to "Fit",
            AspectRatioFrameLayout.RESIZE_MODE_FILL to "Fill",
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Zoom"
        )
        val cur = playerView.resizeMode
        val nextIdx = (modes.indexOfFirst { it.first == cur } + 1) % modes.size
        val (mode, label) = modes[nextIdx]
        playerView.resizeMode = mode
        Toast.makeText(this, "Resize: $label", Toast.LENGTH_SHORT).show()
    }

    private fun togglePlayPause() {
        if (player.isPlaying) {
            player.pause()
            playPauseBtn.text = "▶"
        } else {
            player.play()
            playPauseBtn.text = "❚❚"
        }
        scheduleHideControls()
    }

    private fun seekBy(deltaMs: Long) {
        val dur = player.duration
        var target = player.currentPosition + deltaMs
        if (target < 0) target = 0
        if (dur > 0 && target > dur) target = dur
        player.seekTo(target)
        scheduleHideControls()
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        if (sourcesPanel.visibility == View.VISIBLE) return
        controlsOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            scheduleHideControls()
        } else {
            uiHandler.removeCallbacks(hideControlsRunnable)
        }
    }

    private fun scheduleHideControls() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        if (player.isPlaying && !controlsLocked && sourcesPanel.visibility != View.VISIBLE) {
            uiHandler.postDelayed(hideControlsRunnable, 3500L)
        }
    }

    private fun setupPlayerListener() {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        centerSpinner.visibility = View.VISIBLE
                        playPauseBtn.visibility = View.GONE
                    }
                    Player.STATE_READY -> {
                        centerSpinner.visibility = View.GONE
                        playPauseBtn.visibility = View.VISIBLE
                        val dur = player.duration
                        val live = try { player.isCurrentMediaItemLive } catch (_: Throwable) { false }
                        val valid = live || dur == C.TIME_UNSET || dur > 5000L
                        if (!valid) {
                            rejectCurrentCandidate("১ সেকেন্ডের অ্যাড/প্রিভিউ বাদ")
                        } else {
                            acceptPlayback()
                        }
                    }
                    Player.STATE_ENDED -> {
                        playPauseBtn.text = "▶"
                    }
                    else -> {}
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playPauseBtn.text = if (isPlaying) "❚❚" else "▶"
                if (isPlaying) {
                    scheduleHideControls()
                } else {
                    uiHandler.removeCallbacks(hideControlsRunnable)
                    if (!controlsLocked) setControlsVisible(true)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val codeName = error.errorCodeName
                val cause = error.cause?.message ?: error.message
                if (codeName == "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED" && !triedHlsRetry) {
                    triedHlsRetry = true
                    val src = sources.getOrNull(currentSourceIndex)
                    if (src != null) {
                        playDirectWithExo(currentCandidateUrl, "m3u8", src.headers)
                        return
                    }
                }
                rejectCurrentCandidate("Play failed: $codeName - $cause")
            }
        })
    }

    private fun updateSeekUI() {
        if (!::player.isInitialized) return
        val pos = player.currentPosition.coerceAtLeast(0L)
        val dur = player.duration
        posText.text = formatTime(pos)
        if (dur > 0 && dur != C.TIME_UNSET) {
            durText.text = formatTime(dur)
            val prog = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            if (!seekBar.isPressed) seekBar.progress = prog
        } else {
            durText.text = "00:00"
        }
    }

    private fun startSource(index: Int) {
        if (index !in sources.indices) return
        currentSourceIndex = index
        pendingSourceIndex = index
        val src = sources[index]

        resolveJob?.cancel()
        resolvedFlag.set(false)
        triedHlsRetry = false
        currentPageUrl = src.url

        runOnUiThread {
            centerSpinner.visibility = View.VISIBLE
            playPauseBtn.visibility = View.GONE
            resolvingOverlay.visibility = View.VISIBLE
            resolvingText.text = "লিংক যাচাই হচ্ছে...\n${src.name}"
            setControlsVisible(true)
        }

        updateTitle(src)

        resolveJob = lifecycleScope.launch {
            val probed = withContext(Dispatchers.IO) {
                validateCandidate(src.url, src.headers)
            }

            if (probed.valid) {
                currentCandidateUrl = probed.finalUrl
                src.typeHint = probed.typeHint
                playDirectWithExo(probed.finalUrl, probed.typeHint, src.headers)
            } else {
                val pageUrl = probed.finalUrl.ifBlank { src.url }
                currentPageUrl = pageUrl
                val nextHeaders = HashMap(src.headers)
                nextHeaders["Referer"] = pageUrl
                startWebViewResolve(pageUrl, nextHeaders)
            }
        }
    }

    private fun updateTitle(src: SourceItem) {
        runOnUiThread {
            val line1 = src.name.ifBlank { "Source" }
            titleText.text = if (movieTitle.isNotBlank()) "$line1\n$movieTitle" else line1
        }
    }

    private data class ProbeResult(
        val valid: Boolean,
        val finalUrl: String,
        val typeHint: String,
        val reason: String
    )

    private fun validateCandidate(url: String, baseHeaders: Map<String, String>): ProbeResult {
        if (ignoredUrls.contains(url)) return ProbeResult(false, url, "", "ignored")
        if (isIgnoredUrl(url)) {
            ignoredUrls.add(url)
            return ProbeResult(false, url, "", "ignored url type")
        }

        val headers = HashMap(baseHeaders)
        val cookie = getCookieSafe(url)
        if (!cookie.isNullOrBlank() && !headers.containsKey("Cookie")) {
            headers["Cookie"] = cookie
        }
        if (!headers.containsKey("Referer")) {
            headers["Referer"] = currentPageUrl.ifBlank { url }
        }
        if (!headers.containsKey("User-Agent")) {
            headers["User-Agent"] =
                "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        }

        return try {
            val reqBuilder = Request.Builder().url(url).header("Range", "bytes=0-16383")
            headers.forEach { (k, v) -> if (v.isNotBlank()) reqBuilder.header(k, v) }

            App.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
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

                // Read at most 64KB safely!
                val bytes = readMaxBytes(resp.body?.byteStream(), 65536)
                val text = String(bytes, Charsets.UTF_8)
                val trimmed = text.trimStart()

                // HTML page
                if (trimmed.startsWith("<") && !trimmed.startsWith("<MPD")) {
                    if (trimmed.contains("<MPD", true) || ct.contains("dash+xml")) {
                        return ProbeResult(true, finalUrl, "dash", "DASH ok")
                    }
                    val links = extractUrlsFromHtml(text, finalUrl)
                    val media = links.firstOrNull { isCandidateMediaUrl(it) }
                    if (media != null && media != url) {
                        return validateCandidate(media, headers)
                    }
                    return ProbeResult(false, finalUrl, "html", "HTML page")
                }

                // HLS
                if (trimmed.startsWith("#EXTM3U") || ct.contains("mpegurl") || finalUrl.lowercase().contains(".m3u8")) {
                    if (!trimmed.startsWith("#EXTM3U") && !ct.contains("mpegurl")) {
                        return ProbeResult(false, finalUrl, "m3u8", "not playlist")
                    }
                    if (!isPlaylistUsable(text)) {
                        return ProbeResult(false, finalUrl, "m3u8", "short playlist")
                    }
                    return ProbeResult(true, finalUrl, "m3u8", "HLS ok")
                }

                // DASH
                if (trimmed.contains("<MPD", true) || ct.contains("dash+xml")) {
                    return ProbeResult(true, finalUrl, "dash", "DASH ok")
                }

                // Magic bytes check
                val magicType = detectMagicType(bytes)
                if (magicType != null) {
                    if (totalSize in 1..1_000_000L && magicType == "mp4") {
                        ignoredUrls.add(url)
                        return ProbeResult(false, finalUrl, "video", "small mp4 $totalSize")
                    }
                    return ProbeResult(true, finalUrl, magicType, "magic $magicType")
                }

                // Content-Type video
                val looksVideo = ct.contains("video/") || ct.contains("matroska") ||
                    ct.contains("octet-stream") || isVideoExt(finalUrl) || isVideoExt(url)

                if (looksVideo) {
                    if (totalSize in 1..1_000_000L) {
                        ignoredUrls.add(url)
                        return ProbeResult(false, finalUrl, "video", "small file $totalSize")
                    }
                    return ProbeResult(true, finalUrl, if (isVideoExt(url) && url.lowercase().contains(".mkv")) "video" else "video", "video ok")
                }

                ProbeResult(false, finalUrl, "", "not media (ct=$ct)")
            }
        } catch (t: Throwable) {
            ProbeResult(false, url, "", "probe err: ${t.message}")
        }
    }

    private fun readMaxBytes(stream: java.io.InputStream?, max: Int): ByteArray {
        if (stream == null) return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        try {
            while (total < max) {
                val n = stream.read(buf, 0, minOf(buf.size, max - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
        } catch (_: Throwable) {}
        return out.toByteArray()
    }

    private fun detectMagicType(b: ByteArray): String? {
        if (b.size < 12) return null
        // MP4/MOV: ....ftyp
        if (b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
        ) return "video"
        // MKV/WebM: 1A 45 DF A3
        if ((b[0].toInt() and 0xFF) == 0x1A && (b[1].toInt() and 0xFF) == 0x45 &&
            (b[2].toInt() and 0xFF) == 0xDF && (b[3].toInt() and 0xFF) == 0xA3
        ) return "video"
        // FLV
        if (b[0].toInt() == 'F'.code && b[1].toInt() == 'L'.code && b[2].toInt() == 'V'.code) return "video"
        // RIFF AVI
        if (b[0].toInt() == 'R'.code && b[1].toInt() == 'I'.code && b[2].toInt() == 'F'.code && b[3].toInt() == 'F'.code) return "video"
        // MPEG-TS: 0x47 sync byte (check a couple)
        if ((b[0].toInt() and 0xFF) == 0x47 && (b[188].toInt() and 0xFF) == 0x47) return "video"
        return null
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

    private fun isVideoExt(u: String): Boolean {
        val l = u.lowercase().substringBefore('?')
        return l.endsWith(".mp4") || l.endsWith(".mkv") || l.endsWith(".webm") ||
            l.endsWith(".mov") || l.endsWith(".avi") || l.endsWith(".m4v") || l.endsWith(".ts")
    }

    private fun isIgnoredUrl(u: String): Boolean {
        val l = u.lowercase()
        if (l.startsWith("blob:") || l.startsWith("data:")) return true
        if (l.endsWith(".js") || l.endsWith(".css") || l.endsWith(".png") ||
            l.endsWith(".jpg") || l.endsWith(".jpeg") || l.endsWith(".gif") ||
            l.endsWith(".svg") || l.endsWith(".ico") || l.endsWith(".woff") ||
            l.endsWith(".woff2") || l.endsWith(".ttf") || l.endsWith(".zip") ||
            l.endsWith(".rar") || l.endsWith(".srt") || l.endsWith(".vtt")
        ) return true
        if (l.contains("google-analytics") || l.contains("googletagmanager") ||
            l.contains("doubleclick") || l.contains("facebook.net") ||
            l.contains("googlesyndication")
        ) return true
        if (l.contains("/preview") || l.contains("/sample") || l.contains("ad.mp4") ||
            l.contains("ads.mp4") || l.contains("/ad/")
        ) return true
        // index directory pages
        if (l.contains("index1.") || l.contains("index.html") || l.contains("/dir/")) return true
        return false
    }

    private fun isCandidateMediaUrl(u: String): Boolean {
        if (isIgnoredUrl(u)) return false
        val l = u.lowercase()
        return l.contains(".m3u8") || l.contains(".mpd") || isVideoExt(l) ||
            l.contains("mime=video") || l.contains("type=video") ||
            l.contains("format=m3u8") || l.contains("/hls/") ||
            l.contains("mime_type=video") || l.contains("media_type=video")
    }

    private fun extractUrlsFromHtml(html: String, baseUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        val regex = Regex("""https?://[^\s"'<>\\]+""")
        regex.findAll(html).forEach { m ->
            val u = m.value.trim().trimEnd(',', ';', ')', ']', '}')
            if (u.startsWith("http")) out.add(u)
        }
        val attrRegex = Regex("""(?:href|src|data-src|file|source|url)\s*[:=]\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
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

    private fun isNextPageUrl(u: String): Boolean {
        if (isCandidateMediaUrl(u)) return false
        if (isIgnoredUrl(u)) return false
        val l = u.lowercase()
        val keywords = listOf(
            "hubcloud", "gamerxyt", "hubcdn", "gdf", "gdflix", "filemoon",
            "yetfix", "circleftp", "instant", "dl.", "stream", "drive",
            "/video/", "/file/", "/watch/", "/embed/", "/download/"
        )
        return keywords.any { l.contains(it) }
    }

    private fun getCookieSafe(url: String): String? {
        return try {
            CookieManager.getInstance().getCookie(url)
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.userAgentString = sources.firstOrNull()?.headers?.get("User-Agent")
            ?: "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        s.loadWithOverviewMode = true
        s.useWideViewPort = true

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webChromeClient = WebChromeClient()

        webView.setDownloadListener { url, userAgent, _, mimetype, _ ->
            if (url == null) return@setDownloadListener
            if (isCandidateMediaUrl(url) || (mimetype ?: "").contains("video", true)) {
                val hdrs = HashMap<String, String>()
                if (!userAgent.isNullOrBlank()) hdrs["User-Agent"] = userAgent
                lifecycleScope.launch {
                    val check = withContext(Dispatchers.IO) { validateCandidate(url, hdrs) }
                    if (check.valid) {
                        onMediaFound(check.finalUrl, check.typeHint, hdrs)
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

                    if (inFlightChecks.add(u)) {
                        lifecycleScope.launch {
                            try {
                                val check = withContext(Dispatchers.IO) { validateCandidate(u, hdrs) }
                                if (check.valid) {
                                    onMediaFound(check.finalUrl, check.typeHint, hdrs)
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
                        val check = withContext(Dispatchers.IO) { validateCandidate(u, hdrs) }
                        if (check.valid) onMediaFound(check.finalUrl, check.typeHint, hdrs)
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
                updateResolvingStatus("পেজ লোড হয়েছে: ${hostOf(page)} — লিংক/বাটন খোঁজা হচ্ছে...")
                view?.postDelayed({ autoClickAndExtract(page, 0) }, 1500)
                view?.postDelayed({ extractFromWebView(page) }, 2500)
                view?.postDelayed({ autoClickAndExtract(page, 1) }, 4200)
                view?.postDelayed({ extractFromWebView(page) }, 5500)
                view?.postDelayed({ autoClickAndExtract(page, 2) }, 8000)
                view?.postDelayed({ extractFromWebView(page) }, 10500)
            }
        }
    }

    private fun updateResolvingStatus(msg: String) {
        runOnUiThread {
            resolvingText.text = msg
        }
    }

    private fun hostOf(url: String): String {
        return try {
            val u = Uri.parse(url)
            val host = u.host ?: return url.take(40)
            val path = u.path ?: ""
            val p = if (path.length > 20) path.substring(0, 20) + "..." else path
            "$host$p"
        } catch (_: Throwable) {
            url.take(40)
        }
    }

    private fun startWebViewResolve(url: String, headers: Map<String, String>) {
        resolvingActive = true
        runOnUiThread {
            resolvingOverlay.visibility = View.VISIBLE
            resolvingOverlay.bringToFront()
            resolvingText.text = "ওয়েবপেজ লোড হচ্ছে: ${hostOf(url)}"
            webView.visibility = if (webViewVisible) View.VISIBLE else View.GONE
        }
        val loadHeaders = HashMap<String, String>()
        headers.forEach { (k, v) ->
            if (k.equals("Referer", true) || k.equals("User-Agent", true) || k.equals("Origin", true)) {
                loadHeaders[k] = v
            }
        }
        webView.loadUrl(url, loadHeaders)

        // Timeout check
        uiHandler.postDelayed({
            if (resolvingActive && !resolvedFlag.get()) {
                runOnUiThread {
                    resolvingText.text = "লিংক পাওয়া যাচ্ছে না।\n'ওয়েবপেজ দেখুন' চেপে ম্যানুয়ালি বাটনে চাপুন।"
                    webView.visibility = View.VISIBLE
                    webView.bringToFront()
                    resolvingOverlay.bringToFront()
                    webViewVisible = true
                    webToggleBtn.text = "ওয়েবপেজ লুকান"
                }
            }
        }, 35000L)
    }

    private fun extractFromWebView(pageUrl: String) {
        if (!resolvingActive || resolvedFlag.get()) return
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
                var re2 = /["'](https?:\\?\/\\?\/[^"']+\.(?:m3u8|mp4|mkv|mpd|ts)[^"']*)["']/gi;
                while ((m = re2.exec(html)) !== null) { add(m[1].replace(/\\\//g, '/')); }
              } catch(e) {}
              return out.slice(0, 1500);
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { value ->
            if (!resolvingActive || resolvedFlag.get() || value.isNullOrBlank() || value == "null") return@evaluateJavascript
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
                        if (resolvedFlag.get()) break
                        val check = withContext(Dispatchers.IO) { validateCandidate(cand, sources.getOrNull(currentSourceIndex)?.headers ?: HashMap()) }
                        if (check.valid) {
                            onMediaFound(check.finalUrl, check.typeHint, sources.getOrNull(currentSourceIndex)?.headers ?: HashMap())
                            return@launch
                        }
                    }

                    if (depth < 6 && !resolvedFlag.get()) {
                        val next = urls.firstOrNull {
                            isNextPageUrl(it) && !visitedUrls.contains(it) && it != pageUrl
                        }
                        if (next != null) {
                            visitedUrls.add(next)
                            depth++
                            val nextHeaders = HashMap(sources.getOrNull(currentSourceIndex)?.headers ?: HashMap())
                            nextHeaders["Referer"] = pageUrl
                            startWebViewResolve(next, nextHeaders)
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    private fun autoClickAndExtract(pageUrl: String, step: Int) {
        if (!resolvingActive || resolvedFlag.get()) return
        val js = """
            (function() {
              var groups = [
                ['fsl server', '10gbps', '10 gbps', 'direct download', 'fast download', 'instant download'],
                ['download now', 'download', 'watch', 'play', 'stream', 'server 1', 'server 2'],
                ['circle ftp', 'domain', 'direct ip', 'generate']
              ];
              var kws = groups[Math.min(${step}, groups.length - 1)];
              var skipWords = ['google', 'facebook', 'telegram', 'whatsapp', 'twitter', 'instagram', 'index1', '.zip', '.rar', '.srt', '.jpg', '.png', 'ad-', 'ads'];
              var els = document.querySelectorAll('a, button, input[type=button], input[type=submit]');
              for (var i = 0; i < els.length; i++) {
                var el = els[i];
                var rect = el.getBoundingClientRect();
                if (rect.width === 0 && rect.height === 0) continue;
                var t = ((el.innerText || el.value || '') + ' ' + (el.id || '') + ' ' + (el.className || '') + ' ' + (el.href || '')).toLowerCase();
                var bad = false;
                for (var s = 0; s < skipWords.length; s++) {
                  if (t.indexOf(skipWords[s]) >= 0) { bad = true; break; }
                }
                if (bad) continue;
                for (var k = 0; k < kws.length; k++) {
                  if (t.indexOf(kws[k]) >= 0) {
                    try {
                      if (el.dataset && el.dataset.nxClicked === '1') continue;
                      el.dataset.nxClicked = '1';
                    } catch(e) {}
                    try { el.scrollIntoView({block:'center'}); } catch(e) {}
                    el.click();
                    return 'clicked:' + kws[k];
                  }
                }
              }
              return 'none';
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { res ->
            if (!resolvingActive || resolvedFlag.get()) return@evaluateJavascript
            val r = res?.replace("\"", "") ?: ""
            if (r.startsWith("clicked:")) {
                updateResolvingStatus("বাটন ক্লিক: ${r.take(35)} — অপেক্ষা...")
                webView.postDelayed({ extractFromWebView(pageUrl) }, 2200)
                webView.postDelayed({ autoClickAndExtract(pageUrl, step + 1) }, 4200)
            } else {
                extractFromWebView(pageUrl)
            }
        }
    }

    private fun onMediaFound(url: String, typeHint: String, extraHeaders: Map<String, String>) {
        if (!resolvingActive) return
        if (!resolvedFlag.compareAndSet(false, true)) return

        resolvingActive = false
        currentCandidateUrl = url

        val base = HashMap(sources.getOrNull(currentSourceIndex)?.headers ?: HashMap())
        base.putAll(extraHeaders)
        val cookie = getCookieSafe(url)
        if (!cookie.isNullOrBlank() && !base.containsKey("Cookie")) {
            base["Cookie"] = cookie
        }
        val pageCookie = getCookieSafe(currentPageUrl)
        if (!pageCookie.isNullOrBlank()) {
            val existing = base["Cookie"]
            base["Cookie"] = if (existing.isNullOrBlank()) pageCookie else "$existing; $pageCookie"
        }

        runOnUiThread {
            webView.stopLoading()
            webView.visibility = View.GONE
            resolvingOverlay.visibility = View.GONE
            webViewVisible = false
            webToggleBtn.text = "ওয়েবপেজ দেখুন"
            playDirectWithExo(url, typeHint, base)
        }
    }

    private fun playDirectWithExo(url: String, typeHint: String, headers: Map<String, String>) {
        val merged = HashMap(sources.getOrNull(currentSourceIndex)?.headers ?: HashMap())
        merged.putAll(headers)
        if (!merged.containsKey("Referer")) {
            merged["Referer"] = currentPageUrl.ifBlank { url }
        }
        val cookie = getCookieSafe(url)
        if (!cookie.isNullOrBlank() && !merged.containsKey("Cookie")) {
            merged["Cookie"] = cookie
        }

        runOnUiThread {
            try {
                player.stop()
                player.clearMediaItems()
            } catch (_: Throwable) {}

            player.volume = 0f // mute until validated >5s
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
            centerSpinner.visibility = View.VISIBLE
            playPauseBtn.visibility = View.GONE
        }
    }

    private fun acceptPlayback() {
        runOnUiThread {
            player.volume = 1f
            resolvingActive = false
            resolvingOverlay.visibility = View.GONE
            webView.visibility = View.GONE
            playerView.bringToFront()
            controlsOverlay.bringToFront()
            playPauseBtn.text = if (player.isPlaying) "❚❚" else "▶"
            if (!controlsLocked) setControlsVisible(true)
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

        resolvedFlag.set(false)
        updateResolvingStatus("লিংক বাতিল ($reason)। পরের লিংক খোঁজা হচ্ছে...")

        // Try next source first
        val nextIndex = sources.indices.firstOrNull { i ->
            i > currentSourceIndex && !ignoredUrls.contains(sources[i].url)
        }
        if (nextIndex != null) {
            startSource(nextIndex)
            return
        }

        // Otherwise resume WebView resolution
        resolvingActive = true
        uiHandler.postDelayed({
            runOnUiThread {
                resolvingOverlay.visibility = View.VISIBLE
                resolvingOverlay.bringToFront()
                resolvingText.text = "বিকল্প লিংক খোঁজা হচ্ছে..."
                webView.visibility = View.VISIBLE
                webView.bringToFront()
                webViewVisible = true
                webToggleBtn.text = "ওয়েবপেজ লুকান"
            }
            val page = currentPageUrl
            if (page.isNotBlank()) {
                autoClickAndExtract(page, 3)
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
        uiHandler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) player.release()
        try {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        } catch (_: Throwable) {}
    }
}
