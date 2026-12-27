package com.nexus.stream

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.media.MediaCodecList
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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
        var typeHint: String,
        var supportsRange: Boolean? = null
    )

    private data class ProbeResult(
        val valid: Boolean,
        val finalUrl: String,
        val typeHint: String,
        val reason: String,
        val supportsRange: Boolean = true
    )

    private data class AudioTrackItem(
        val groupIndex: Int,
        val trackIndex: Int,
        val group: Tracks.Group,
        val label: String,
        val selected: Boolean
    )

    private data class SubtitleItem(
        val label: String,
        val group: Tracks.Group?,
        val trackIndex: Int,
        val selected: Boolean,
        val action: String = "track" // track / load_file / load_internet / first_available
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
    private lateinit var rewindBtn: View
    private lateinit var playPauseBtn: TextView
    private lateinit var centerSpinner: ProgressBar
    private lateinit var forwardBtn: View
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
    private var pendingSubtitle: SubtitleItem? = null

    // Audio tracks panel
    private lateinit var audioPanel: LinearLayout
    private lateinit var audioListLayout: LinearLayout
    private lateinit var audioApplyBtn: TextView
    private lateinit var audioCancelBtn: TextView
    private var pendingAudioIndex: Int = -1
    private var audioItems: List<AudioTrackItem> = emptyList()
    private var returnToSourcesAfterAudio = false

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
    private var isUserSeeking = false
    private var autoTriedSeekSource = false
    private var audioAutoFixed = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable {
        if (player.isPlaying && !controlsLocked && !resolvingActive && sourcesPanel.visibility != View.VISIBLE && audioPanel.visibility != View.VISIBLE) {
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
        volumeControlStream = AudioManager.STREAM_MUSIC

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
                val h = headersList?.getOrNull(i) ?: HashMap()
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
        buildAudioPanel()

        setContentView(root)

        // TrackSelector + Audio Offload disable (reflection, compile-safe)
        val trackSelector = DefaultTrackSelector(this)
        disableAudioOffloadViaReflection(trackSelector)

        val renderersFactory = DefaultRenderersFactory(this)

        player = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .setMediaSourceFactory(DefaultMediaSourceFactory(createDataSourceFactory(baseHeaders)))
            .build()

        playerView.player = player
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            player.setHandleAudioBecomingNoisy(true)
        } catch (_: Throwable) {}
        player.volume = 1f

        setupPlayerListener()

        root.setOnClickListener {
            if (controlsLocked) return@setOnClickListener
            if (sourcesPanel.visibility == View.VISIBLE || audioPanel.visibility == View.VISIBLE) return@setOnClickListener
            setControlsVisible(!controlsVisible)
        }

        uiHandler.post(progressRunnable)

        currentPageUrl = initialUrl
        visitedUrls.add(initialUrl)
        startSource(0)
    }

    private fun disableAudioOffloadViaReflection(selector: DefaultTrackSelector) {
        try {
            val prefsClass = Class.forName("androidx.media3.exoplayer.audio.AudioOffloadPreferences")
            val builderClass = Class.forName("androidx.media3.exoplayer.audio.AudioOffloadPreferences\$Builder")
            val builder = builderClass.getDeclaredConstructor().newInstance()
            val setMode = builderClass.getMethod("setAudioOffloadMode", Int::class.javaPrimitiveType)
            setMode.invoke(builder, 0) // AUDIO_OFFLOAD_MODE_DISABLED
            val prefs = builderClass.getMethod("build").invoke(builder)
            val setPrefs = selector.javaClass.methods.firstOrNull {
                it.name == "setAudioOffloadPreferences" && it.parameterCount == 1
            }
            setPrefs?.invoke(selector, prefs)
        } catch (_: Throwable) {}
    }

    private fun createDataSourceFactory(headers: Map<String, String>): DefaultHttpDataSource.Factory {
        return DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(25000)
            .setReadTimeoutMs(25000)
    }

    // ---------------- Resolving UI ----------------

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
        resolvingOverlay.addView(spinner, LinearLayout.LayoutParams(dp(52), dp(52)))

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

    // ---------------- Player Controls (Thick/Bold) ----------------

    private fun makeCircleBg(fill: Int, strokeColor: Int = Color.WHITE, strokeDp: Int = 2): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            setStroke(dp(strokeDp), strokeColor)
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
            textSize = 28f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(4), 0, dp(14), 0)
            setOnClickListener { finish() }
        })
        titleText = TextView(this).apply {
            text = movieTitle
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        topBar.addView(titleText, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(View(this), LinearLayout.LayoutParams(dp(40), dp(1)))
        controlsOverlay.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Center controls
        centerBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        rewindBtn = SkipCircleView(this, forward = false, seconds = 10).apply {
            setOnClickListener { seekBy(-10_000L) }
        }
        centerBar.addView(rewindBtn, LinearLayout.LayoutParams(dp(92), dp(92)).apply {
            rightMargin = dp(26)
        })

        val playContainer = FrameLayout(this)
        playPauseBtn = TextView(this).apply {
            text = "▶"
            textSize = 38f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = makeCircleBg(Color.parseColor("#33000000"), Color.WHITE, 3)
            setOnClickListener { togglePlayPause() }
        }
        playContainer.addView(playPauseBtn, FrameLayout.LayoutParams(dp(84), dp(84), Gravity.CENTER))

        centerSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#4B7BFF"))
            visibility = View.GONE
        }
        playContainer.addView(centerSpinner, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER))
        centerBar.addView(playContainer)

        forwardBtn = SkipCircleView(this, forward = true, seconds = 10).apply {
            setOnClickListener { seekBy(10_000L) }
        }
        centerBar.addView(forwardBtn, LinearLayout.LayoutParams(dp(92), dp(92)).apply {
            leftMargin = dp(26)
        })

        controlsOverlay.addView(centerBar, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // Bottom bar
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#66000000"))
            setPadding(dp(16), dp(10), dp(16), dp(14))
        }

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        posText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, dp(12), 0)
        }
        seekBar = SeekBar(this).apply {
            progressDrawable = buildThickSeekBarDrawable()
            thumb = buildThumbDrawable()
            splitTrack = false
            progressTintList = ColorStateList.valueOf(Color.WHITE)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            minHeight = dp(44)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = player.duration
                        if (dur > 0 && dur != C.TIME_UNSET) {
                            val pos = (dur * progress / 1000L)
                            posText.text = formatTime(pos)
                        }
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isUserSeeking = true
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isUserSeeking = false
                    val dur = player.duration
                    if (dur > 0 && dur != C.TIME_UNSET && sb != null) {
                        val target = (dur * sb.progress / 1000L).coerceAtLeast(0L)
                        player.seekTo(target)
                        posText.text = formatTime(target)
                        scheduleHideControls()
                    }
                }
            })
        }
        seekRow.addView(posText)
        seekRow.addView(seekBar, LinearLayout.LayoutParams(0, dp(48), 1f))
        durText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), 0, 0, 0)
        }
        seekRow.addView(durText)
        bottomBar.addView(seekRow)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }

        lockBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#22FFFFFF"))
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener {
                controlsLocked = !controlsLocked
                lockLabel.text = if (controlsLocked) "Locked" else "Lock"
                if (controlsLocked) setControlsVisible(false)
            }
        }
        lockBtn.addView(TextView(this).apply {
            text = "🔒"
            textSize = 22f
            setTextColor(Color.WHITE)
        })
        lockLabel = TextView(this).apply {
            text = "Lock"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), 0, 0, 0)
        }
        lockBtn.addView(lockLabel)
        actionRow.addView(lockBtn, LinearLayout.LayoutParams(0, dp(52), 1f).apply { rightMargin = dp(8) })

        resizeBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#22FFFFFF"))
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { cycleResizeMode() }
        }
        resizeBtn.addView(TextView(this).apply {
            text = "⛶"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        resizeBtn.addView(TextView(this).apply {
            text = "Resize"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), 0, 0, 0)
        })
        actionRow.addView(resizeBtn, LinearLayout.LayoutParams(0, dp(52), 1f).apply { rightMargin = dp(8) })

        sourceBtn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#22FFFFFF"))
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { openSourcesPanel() }
        }
        sourceBtn.addView(TextView(this).apply {
            text = "☰"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        sourceBtn.addView(TextView(this).apply {
            text = "Source"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), 0, 0, 0)
        })
        actionRow.addView(sourceBtn, LinearLayout.LayoutParams(0, dp(52), 1f))

        bottomBar.addView(actionRow)
        controlsOverlay.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    }

    private fun buildThickSeekBarDrawable(): Drawable {
        val track = GradientDrawable().apply {
            setColor(Color.parseColor("#55FFFFFF"))
            cornerRadius = dp(3).toFloat()
            setSize(0, dp(6))
        }
        val progress = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(3).toFloat()
            setSize(0, dp(6))
        }
        return LayerDrawable(arrayOf(track, ClipDrawable(progress, Gravity.LEFT, ClipDrawable.HORIZONTAL)))
    }

    private fun buildThumbDrawable(): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.WHITE)
        setSize(dp(22), dp(22))
    }

    private inner class SkipCircleView(
        context: Context,
        private val forward: Boolean,
        private val seconds: Int
    ) : View(context) {
        private val strokeW = dp(4).toFloat()
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = strokeW
            strokeCap = Paint.Cap.ROUND
        }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = dp(18).toFloat()
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(cx, cy) - strokeW * 1.8f
            val rect = RectF(cx - r, cy - r, cx + r, cy + r)

            val startAngle = if (forward) -55f else -125f
            val sweepAngle = if (forward) 250f else -250f
            canvas.drawArc(rect, startAngle, sweepAngle, false, arcPaint)

            val endAngle = startAngle + sweepAngle
            val rad = Math.toRadians(endAngle.toDouble())
            val ex = cx + (r * Math.cos(rad)).toFloat()
            val ey = cy + (r * Math.sin(rad)).toFloat()
            val tangent = Math.toRadians((endAngle + if (forward) 90.0 else -90.0))
            val dirX = Math.cos(tangent).toFloat()
            val dirY = Math.sin(tangent).toFloat()
            val perpX = -dirY
            val perpY = dirX
            val size = dp(12).toFloat()

            val path = android.graphics.Path()
            path.moveTo(ex + dirX * size, ey + dirY * size)
            path.lineTo(ex + perpX * size * 0.8f, ey + perpY * size * 0.8f)
            path.lineTo(ex - perpX * size * 0.8f, ey - perpY * size * 0.8f)
            path.close()
            canvas.drawPath(path, arrowPaint)

            val text = seconds.toString()
            val bounds = Rect()
            textPaint.getTextBounds(text, 0, text.length, bounds)
            canvas.drawText(text, cx, cy - bounds.exactCenterY(), textPaint)
        }
    }

    // ---------------- Sources / Subtitles Panel ----------------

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
            textSize = 28f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, dp(20), 0)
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
        val profileBtn = TextView(this).apply {
            text = "   Profile 1  ⚙"
            textSize = 14f
            setTextColor(Color.parseColor("#CCCCCC"))
            setPadding(dp(4), dp(6), dp(8), dp(6))
            setOnClickListener { openAudioPanelFromSources() }
        }
        leftHeader.addView(profileBtn)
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
            text = "   Auto  ⚙"
            textSize = 14f
            setTextColor(Color.parseColor("#CCCCCC"))
            setPadding(dp(4), dp(6), dp(8), dp(6))
            setOnClickListener {
                val first = findFirstSubtitle()
                if (first != null) {
                    pendingSubtitle = first
                    refreshSourcesPanel()
                    Toast.makeText(this@PlayerActivity, "First subtitle selected", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@PlayerActivity, "কোনো সাবটাইটেল ট্র্যাক নেই", Toast.LENGTH_SHORT).show()
                }
            }
        })
        headerRow.addView(rightHeader, LinearLayout.LayoutParams(0, -2, 1f))
        sourcesPanel.addView(headerRow)

        val bodyRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        val leftScroll = ScrollView(this)
        sourcesListLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        leftScroll.addView(sourcesListLayout)
        bodyRow.addView(leftScroll, LinearLayout.LayoutParams(0, 0, 1f).apply {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        })

        val rightScroll = ScrollView(this)
        subtitlesListLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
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

        val audioShortcut = TextView(this).apply {
            text = "🎵 Audio tracks"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#222222"))
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener { openAudioPanelFromSources() }
        }
        footer.addView(audioShortcut, LinearLayout.LayoutParams(0, -2, 1f))

        cancelBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(22), dp(10), dp(22), dp(10))
            background = GradientDrawable().apply {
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
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener { applySourcesAndSubtitle() }
        }
        footer.addView(applyBtn)

        sourcesPanel.addView(footer)
        root.addView(sourcesPanel, FrameLayout.LayoutParams(-1, -1))
    }

    private fun openSourcesPanel() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        pendingSourceIndex = currentSourceIndex
        pendingSubtitle = null
        refreshSourcesPanel()
        sourcesPanel.visibility = View.VISIBLE
        sourcesPanel.bringToFront()
    }

    private fun closeSourcesPanel() {
        sourcesPanel.visibility = View.GONE
        scheduleHideControls()
    }

    private fun applySourcesAndSubtitle() {
        // Apply subtitle
        applySubtitleSelection(pendingSubtitle)

        val targetSource = pendingSourceIndex
        val sourceChanged = targetSource != currentSourceIndex
        closeSourcesPanel()

        if (sourceChanged && targetSource in sources.indices) {
            startSource(targetSource)
        }
    }

    private fun applySubtitleSelection(sub: SubtitleItem?) {
        try {
            val builder = player.trackSelectionParameters.buildUpon()
            builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
            if (sub != null && sub.group != null && sub.action == "track") {
                builder.addOverride(TrackSelectionOverride(sub.group.mediaTrackGroup, sub.trackIndex))
            } else if (sub != null && sub.action == "first_available") {
                val first = findFirstSubtitle()
                if (first?.group != null) {
                    builder.addOverride(TrackSelectionOverride(first.group.mediaTrackGroup, first.trackIndex))
                }
            }
            player.trackSelectionParameters = builder.build()
        } catch (_: Throwable) {}
    }

    private fun findFirstSubtitle(): SubtitleItem? {
        try {
            for (g in player.currentTracks.groups) {
                if (g.type == C.TRACK_TYPE_TEXT && g.length > 0) {
                    val f = g.getTrackFormat(0)
                    return SubtitleItem(
                        label = formatLanguage(f).ifBlank { "Subtitle" },
                        group = g,
                        trackIndex = 0,
                        selected = true,
                        action = "track"
                    )
                }
            }
        } catch (_: Throwable) {}
        return null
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
                setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(4), dp(12), dp(4), dp(12))
                setOnClickListener {
                    pendingSourceIndex = i
                    refreshSourcesPanel()
                }
            }
            sourcesListLayout.addView(tv)
        }

        subtitlesListLayout.removeAllViews()

        // Current embedded subtitle tracks
        val subs = mutableListOf<SubtitleItem>()
        var currentSelectedSub: SubtitleItem? = null

        // None
        val noneSelected = pendingSubtitle == null && !hasSelectedTextTrack()
        subs.add(
            SubtitleItem(
                label = "No Subtitles",
                group = null,
                trackIndex = -1,
                selected = noneSelected || (pendingSubtitle?.action == "none"),
                action = "none"
            )
        )

        // Embedded tracks
        val embedded = mutableListOf<SubtitleItem>()
        try {
            for (g in player.currentTracks.groups) {
                if (g.type == C.TRACK_TYPE_TEXT) {
                    for (i in 0 until g.length) {
                        val f = g.getTrackFormat(i)
                        val lang = formatLanguage(f).ifBlank { "Subtitle" }
                        val label = if (!f.label.isNullOrBlank() && !f.label.equals(lang, true))
                            "$lang (${f.label})" else lang
                        val item = SubtitleItem(label, g, i, g.isTrackSelected(i), "track")
                        embedded.add(item)
                        if (g.isTrackSelected(i)) currentSelectedSub = item
                    }
                }
            }
        } catch (_: Throwable) {}

        if (pendingSubtitle == null) {
            pendingSubtitle = currentSelectedSub ?: subs[0]
        }

        for (e in embedded) {
            val isSel = pendingSubtitle?.group?.mediaTrackGroup == e.group?.mediaTrackGroup &&
                pendingSubtitle?.trackIndex == e.trackIndex
            val tv = TextView(this).apply {
                text = (if (isSel) "✓   " else "      ") + e.label
                setTextColor(if (isSel) Color.WHITE else Color.parseColor("#CCCCCC"))
                textSize = 16f
                setTypeface(null, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(4), dp(12), dp(4), dp(12))
                setOnClickListener {
                    pendingSubtitle = e
                    refreshSourcesPanel()
                }
            }
            subtitlesListLayout.addView(tv)
        }

        // Placeholders like screenshot
        val placeholders = listOf(
            SubtitleItem("Load from file", null, -1, false, "load_file"),
            SubtitleItem("Load from Internet", null, -1, false, "load_internet"),
            SubtitleItem("Load first available", null, -1, false, "first_available")
        )
        for (p in placeholders) {
            val tv = TextView(this).apply {
                text = "+   ${p.label}"
                setTextColor(Color.parseColor("#AAAAAA"))
                textSize = 16f
                setPadding(dp(4), dp(12), dp(4), dp(12))
                setOnClickListener {
                    when (p.action) {
                        "first_available" -> {
                            val first = findFirstSubtitle()
                            if (first != null) {
                                pendingSubtitle = first
                                refreshSourcesPanel()
                                Toast.makeText(this@PlayerActivity, "First subtitle selected", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this@PlayerActivity, "কোনো সাবটাইটেল নেই", Toast.LENGTH_SHORT).show()
                            }
                        }
                        else -> Toast.makeText(this@PlayerActivity, "${p.label} এখনো সাপোর্টেড নয়", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            subtitlesListLayout.addView(tv)
        }
    }

    private fun hasSelectedTextTrack(): Boolean {
        return try {
            player.currentTracks.groups.any { g ->
                g.type == C.TRACK_TYPE_TEXT && (0 until g.length).any { g.isTrackSelected(it) }
            }
        } catch (_: Throwable) { false }
    }

    // ---------------- Audio Tracks Panel ----------------

    private fun buildAudioPanel() {
        audioPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F2050505"))
            visibility = View.GONE
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(20))
        }
        header.addView(TextView(this).apply {
            text = "←"
            textSize = 28f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 0, dp(20), 0)
            setOnClickListener { closeAudioPanel() }
        })
        header.addView(TextView(this).apply {
            text = "Audio tracks"
            textSize = 24f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        audioPanel.addView(header)

        val scroll = ScrollView(this)
        audioListLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(audioListLayout)
        audioPanel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }

        audioCancelBtn = TextView(this).apply {
            text = "Cancel"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#222222"))
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener { closeAudioPanel() }
        }
        footer.addView(audioCancelBtn, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })

        audioApplyBtn = TextView(this).apply {
            text = "Apply"
            setTextColor(Color.BLACK)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(26), dp(12), dp(26), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(6).toFloat()
            }
            setOnClickListener { applyAudioSelection() }
        }
        footer.addView(audioApplyBtn)

        audioPanel.addView(footer)
        root.addView(audioPanel, FrameLayout.LayoutParams(-1, -1))
    }

    private fun openAudioPanelFromSources() {
        returnToSourcesAfterAudio = true
        sourcesPanel.visibility = View.GONE
        openAudioPanel()
    }

    private fun openAudioPanel() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        collectAudioTracks()
        pendingAudioIndex = audioItems.indexOfFirst { it.selected }.let { if (it < 0) 0 else it }
        refreshAudioPanel()
        audioPanel.visibility = View.VISIBLE
        audioPanel.bringToFront()
    }

    private fun closeAudioPanel() {
        audioPanel.visibility = View.GONE
        if (returnToSourcesAfterAudio) {
            returnToSourcesAfterAudio = false
            pendingSourceIndex = currentSourceIndex
            pendingSubtitle = null
            refreshSourcesPanel()
            sourcesPanel.visibility = View.VISIBLE
            sourcesPanel.bringToFront()
        } else {
            scheduleHideControls()
        }
    }

    private fun collectAudioTracks() {
        val list = mutableListOf<AudioTrackItem>()
        try {
            var gi = 0
            for (g in player.currentTracks.groups) {
                if (g.type == C.TRACK_TYPE_AUDIO) {
                    for (ti in 0 until g.length) {
                        val f = g.getTrackFormat(ti)
                        list.add(
                            AudioTrackItem(
                                groupIndex = gi,
                                trackIndex = ti,
                                group = g,
                                label = audioLabel(f),
                                selected = g.isTrackSelected(ti)
                            )
                        )
                    }
                    gi++
                }
            }
        } catch (_: Throwable) {}
        audioItems = list
    }

    private fun refreshAudioPanel() {
        audioListLayout.removeAllViews()
        if (audioItems.isEmpty()) {
            audioListLayout.addView(TextView(this).apply {
                text = "Audio track লোড হচ্ছে..."
                setTextColor(Color.parseColor("#AAAAAA"))
                textSize = 16f
                setPadding(dp(4), dp(20), dp(4), dp(20))
            })
            return
        }
        if (pendingAudioIndex !in audioItems.indices) pendingAudioIndex = 0

        for ((idx, item) in audioItems.withIndex()) {
            val isSel = idx == pendingAudioIndex
            val tv = TextView(this).apply {
                text = (if (isSel) "✓   " else "      ") + item.label
                setTextColor(if (isSel) Color.WHITE else Color.parseColor("#AAAAAA"))
                textSize = 17f
                setTypeface(null, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(4), dp(14), dp(4), dp(14))
                setOnClickListener {
                    pendingAudioIndex = idx
                    refreshAudioPanel()
                }
            }
            audioListLayout.addView(tv)
        }
    }

    private fun applyAudioSelection() {
        try {
            if (pendingAudioIndex in audioItems.indices) {
                val item = audioItems[pendingAudioIndex]
                val builder = player.trackSelectionParameters.buildUpon()
                builder.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                builder.addOverride(TrackSelectionOverride(item.group.mediaTrackGroup, item.trackIndex))
                player.trackSelectionParameters = builder.build()
                player.volume = 1f
                Toast.makeText(this, "Audio: ${item.label}", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {}
        audioAutoFixed = true
        closeAudioPanel()
    }

    private fun audioLabel(f: Format): String {
        val lang = formatLanguage(f)
        val ch = formatChannels(f.channelCount)
        val codec = formatCodec(f.sampleMimeType)
        val parts = mutableListOf<String>()
        if (lang.isNotBlank()) parts.add(lang)
        if (ch.isNotBlank()) parts.add(ch)
        if (codec.isNotBlank()) parts.add(codec)
        return parts.joinToString(" • ").ifBlank { "Audio" }
    }

    private fun formatLanguage(f: Format): String {
        val raw = (f.language ?: "").lowercase()
        val mapped = when (raw) {
            "hi", "hin" -> "Hindi"
            "kn", "kan" -> "Kannada"
            "en", "eng" -> "English"
            "ta", "tam" -> "Tamil"
            "te", "tel" -> "Telugu"
            "ml", "mal" -> "Malayalam"
            "bn", "ben" -> "Bengali"
            "mr", "mar" -> "Marathi"
            "gu", "guj" -> "Gujarati"
            "pa", "pan" -> "Punjabi"
            "ur", "urd" -> "Urdu"
            "ja", "jpn" -> "Japanese"
            "ko", "kor" -> "Korean"
            "es", "spa" -> "Spanish"
            "fr", "fra", "fre" -> "French"
            "de", "deu", "ger" -> "German"
            "zh", "zho", "chi" -> "Chinese"
            "ru", "rus" -> "Russian"
            "ar", "ara" -> "Arabic"
            else -> ""
        }
        if (mapped.isNotBlank()) return mapped
        if (!f.label.isNullOrBlank()) return f.label!!
        if (raw.isNotBlank()) return raw.uppercase()
        return "Undefined"
    }

    private fun formatChannels(count: Int): String = when (count) {
        1 -> "Mono"
        2 -> "2.0"
        6 -> "5.1"
        8 -> "7.1"
        else -> if (count > 0) "${count}ch" else ""
    }

    private fun formatCodec(mime: String?): String {
        val m = (mime ?: "").lowercase()
        return when {
            m.contains("eac3") -> "E-AC3"
            m.contains("ac3") -> "AC3"
            m.contains("mp4a") || m.contains("aac") -> "AAC"
            m.contains("opus") -> "OPUS"
            m.contains("vorbis") -> "VORBIS"
            m.contains("flac") -> "FLAC"
            m.contains("dts") -> "DTS"
            m.contains("truehd") -> "TrueHD"
            m.contains("mpeg") -> "MP3"
            m.isNotBlank() -> m.substringAfter('/').uppercase()
            else -> ""
        }
    }

    // ---------------- Player logic ----------------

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
        try {
            val dur = player.duration
            val cur = player.currentPosition.coerceAtLeast(0L)
            var target = cur + deltaMs
            if (target < 0) target = 0
            if (dur > 0 && dur != C.TIME_UNSET && target > dur) target = dur

            val seekable = player.isCurrentMediaItemSeekable
            if (!seekable) {
                Toast.makeText(this, "এই সোর্সে Skip সাপোর্ট নেই", Toast.LENGTH_SHORT).show()
                return
            }

            player.seekTo(target)
            posText.text = formatTime(target)
            if (dur > 0 && dur != C.TIME_UNSET) {
                seekBar.progress = ((target * 1000L) / dur).toInt().coerceIn(0, 1000)
            }
            if (!player.isPlaying) player.play()
            scheduleHideControls()
        } catch (_: Throwable) {}
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        if (sourcesPanel.visibility == View.VISIBLE || audioPanel.visibility == View.VISIBLE) return
        controlsOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) scheduleHideControls() else uiHandler.removeCallbacks(hideControlsRunnable)
    }

    private fun scheduleHideControls() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        if (player.isPlaying && !controlsLocked &&
            sourcesPanel.visibility != View.VISIBLE && audioPanel.visibility != View.VISIBLE
        ) {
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
                if (isPlaying) scheduleHideControls()
                else {
                    uiHandler.removeCallbacks(hideControlsRunnable)
                    if (!controlsLocked) setControlsVisible(true)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (sourcesPanel.visibility == View.VISIBLE) refreshSourcesPanel()
                if (audioPanel.visibility == View.VISIBLE) {
                    collectAudioTracks()
                    refreshAudioPanel()
                }
                if (!audioAutoFixed) {
                    ensureSupportedAudioTrack()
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

    private fun ensureSupportedAudioTrack() {
        try {
            val audioGroups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            if (audioGroups.isEmpty()) return

            var selectedMime: String? = null
            for (g in audioGroups) {
                for (i in 0 until g.length) {
                    if (g.isTrackSelected(i)) {
                        selectedMime = g.getTrackFormat(i).sampleMimeType
                    }
                }
            }
            if (selectedMime == null) return

            if (!hasDecoderFor(selectedMime)) {
                for (g in audioGroups) {
                    for (i in 0 until g.length) {
                        val mime = g.getTrackFormat(i).sampleMimeType ?: continue
                        if (hasDecoderFor(mime)) {
                            val builder = player.trackSelectionParameters.buildUpon()
                            builder.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            builder.addOverride(TrackSelectionOverride(g.mediaTrackGroup, i))
                            player.trackSelectionParameters = builder.build()
                            audioAutoFixed = true
                            Toast.makeText(
                                this,
                                "ডিভাইসে $selectedMime সাপোর্ট নেই — অন্য অডিও ট্র্যাক চালু হলো",
                                Toast.LENGTH_LONG
                            ).show()
                            return
                        }
                    }
                }
                audioAutoFixed = true
                Toast.makeText(
                    this,
                    "ডিভাইসে $selectedMime অডিও ডিকোডার নেই — Audio tracks থেকে অন্য ট্র্যাক বেছে নিন",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                audioAutoFixed = true
            }
        } catch (_: Throwable) {}
    }

    private fun hasDecoderFor(mime: String): Boolean {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (!info.isEncoder && info.supportedTypes.any { it.equals(mime, true) }) return true
            }
            false
        } catch (_: Throwable) {
            true
        }
    }

    private fun updateSeekUI() {
        if (!::player.isInitialized) return
        val pos = player.currentPosition.coerceAtLeast(0L)
        val dur = player.duration
        if (!isUserSeeking) {
            posText.text = formatTime(pos)
            if (dur > 0 && dur != C.TIME_UNSET) {
                durText.text = formatTime(dur)
                val prog = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                seekBar.progress = prog
            } else {
                durText.text = "00:00"
            }
        }
    }

    private fun startSource(index: Int) {
        if (index !in sources.indices) return
        currentSourceIndex = index
        pendingSourceIndex = index
        audioAutoFixed = false
        autoTriedSeekSource = false
        pendingSubtitle = null

        val src = sources[index]

        resolveJob?.cancel()
        resolvedFlag.set(false)
        triedHlsRetry = false
        currentPageUrl = src.url

        runOnUiThread {
            centerSpinner.visibility = View.VISIBLE
            playPauseBtn.visibility = View.GONE
            resolvingOverlay.visibility = View.VISIBLE
            resolvingOverlay.bringToFront()
            resolvingText.text = "লিংক যাচাই হচ্ছে...\n${src.name}"
            setControlsVisible(true)
            titleText.text = if (movieTitle.isNotBlank()) "${src.name}\n$movieTitle" else src.name
        }

        resolveJob = lifecycleScope.launch {
            val probed = withContext(Dispatchers.IO) {
                validateCandidate(src.url, src.headers)
            }

            if (probed.valid) {
                currentCandidateUrl = probed.finalUrl
                src.typeHint = probed.typeHint
                src.supportsRange = probed.supportsRange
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
                    return ProbeResult(false, url, "", "HTTP $code", false)
                }

                val finalUrl = resp.request.url.toString()
                val ct = (resp.header("Content-Type") ?: "").lowercase()
                val contentRange = resp.header("Content-Range")
                val acceptRanges = resp.header("Accept-Ranges")?.contains("bytes", true) == true
                val contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L

                var totalSize = contentLength
                if (!contentRange.isNullOrBlank()) {
                    val slash = contentRange.lastIndexOf('/')
                    if (slash >= 0) {
                        totalSize = contentRange.substring(slash + 1).trim().toLongOrNull() ?: totalSize
                    }
                }

                val supportsRange = code == 206 || acceptRanges

                val bytes = readMaxBytes(resp.body?.byteStream(), 65536)
                val text = String(bytes, Charsets.UTF_8)
                val trimmed = text.trimStart()

                if (trimmed.startsWith("<") && !trimmed.startsWith("<MPD")) {
                    if (trimmed.contains("<MPD", true) || ct.contains("dash+xml")) {
                        return ProbeResult(true, finalUrl, "dash", "DASH ok", supportsRange)
                    }
                    val links = extractUrlsFromHtml(text, finalUrl)
                    val media = links.firstOrNull { isCandidateMediaUrl(it) }
                    if (media != null && media != url) {
                        return validateCandidate(media, headers)
                    }
                    return ProbeResult(false, finalUrl, "html", "HTML page", supportsRange)
                }

                if (trimmed.startsWith("#EXTM3U") || ct.contains("mpegurl") || finalUrl.lowercase().contains(".m3u8")) {
                    if (!trimmed.startsWith("#EXTM3U") && !ct.contains("mpegurl")) {
                        return ProbeResult(false, finalUrl, "m3u8", "not playlist", supportsRange)
                    }
                    if (!isPlaylistUsable(text)) {
                        return ProbeResult(false, finalUrl, "m3u8", "short playlist", supportsRange)
                    }
                    return ProbeResult(true, finalUrl, "m3u8", "HLS ok", true)
                }

                if (trimmed.contains("<MPD", true) || ct.contains("dash+xml")) {
                    return ProbeResult(true, finalUrl, "dash", "DASH ok", true)
                }

                val magicType = detectMagicType(bytes)
                if (magicType != null) {
                    if (totalSize in 1..1_000_000L && magicType == "video") {
                        ignoredUrls.add(url)
                        return ProbeResult(false, finalUrl, "video", "small file", supportsRange)
                    }
                    return ProbeResult(true, finalUrl, magicType, "magic $magicType", supportsRange)
                }

                val looksVideo = ct.contains("video/") || ct.contains("matroska") ||
                    ct.contains("octet-stream") || isVideoExt(finalUrl) || isVideoExt(url)

                if (looksVideo) {
                    if (totalSize in 1..1_000_000L) {
                        ignoredUrls.add(url)
                        return ProbeResult(false, finalUrl, "video", "small file", supportsRange)
                    }
                    return ProbeResult(true, finalUrl, "video", "video ok", supportsRange)
                }

                ProbeResult(false, finalUrl, "", "not media (ct=$ct)", supportsRange)
            }
        } catch (t: Throwable) {
            ProbeResult(false, url, "", "probe err: ${t.message}", false)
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
        if (b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
        ) return "video"
        if ((b[0].toInt() and 0xFF) == 0x1A && (b[1].toInt() and 0xFF) == 0x45 &&
            (b[2].toInt() and 0xFF) == 0xDF && (b[3].toInt() and 0xFF) == 0xA3
        ) return "video"
        if (b[0].toInt() == 'F'.code && b[1].toInt() == 'L'.code && b[2].toInt() == 'V'.code) return "video"
        if (b[0].toInt() == 'R'.code && b[1].toInt() == 'I'.code && b[2].toInt() == 'F'.code && b[3].toInt() == 'F'.code) return "video"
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
                updateResolvingStatus("পেজ লোড হয়েছে: ${hostOf(page)} — লিংক/বাটন খোঁজা হচ্ছে...")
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
            controlsOverlay.visibility = View.GONE
        }
        val loadHeaders = HashMap<String, String>()
        headers.forEach { (k, v) ->
            if (k.equals("Referer", true) || k.equals("User-Agent", true) || k.equals("Origin", true)) {
                loadHeaders[k] = v
            }
        }
        webView.loadUrl(url, loadHeaders)

        uiHandler.postDelayed({
            if (resolvingActive && !resolvedFlag.get()) {
                runOnUiThread {
                    resolvingText.text = "লিংক পাওয়া যাচ্ছে না।\n'ওয়েবপেজ দেখুন' চেপে ম্যানুয়ালি বাটনে চাপুন।"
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
                        val check = withContext(Dispatchers.IO) {
                            validateCandidate(cand, sources.getOrNull(currentSourceIndex)?.headers ?: HashMap())
                        }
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
        sources.getOrNull(currentSourceIndex)?.supportsRange = true
        sources.getOrNull(currentSourceIndex)?.typeHint = typeHint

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
            controlsOverlay.visibility = View.VISIBLE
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

            player.volume = 1f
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
            controlsOverlay.visibility = View.VISIBLE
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
            controlsOverlay.visibility = View.VISIBLE
            playPauseBtn.text = if (player.isPlaying) "❚❚" else "▶"
            if (!controlsLocked) setControlsVisible(true)

            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                Toast.makeText(this, "Media volume 0 — ভলিউম বাড়ান", Toast.LENGTH_LONG).show()
            }

            val seekable = try { player.isCurrentMediaItemSeekable } catch (_: Throwable) { false }
            val src = sources.getOrNull(currentSourceIndex)
            val rangeOk = src?.supportsRange != false

            if (!seekable || !rangeOk) {
                if (!autoTriedSeekSource) {
                    autoTriedSeekSource = true
                    val nextIdx = sources.indices.firstOrNull {
                        it != currentSourceIndex && !ignoredUrls.contains(sources[it].url)
                    }
                    if (nextIdx != null) {
                        Toast.makeText(
                            this,
                            "এই সোর্সে Skip সাপোর্ট নেই — পরের সোর্সে যাচ্ছি...",
                            Toast.LENGTH_LONG
                        ).show()
                        startSource(nextIdx)
                        return@runOnUiThread
                    }
                }
                Toast.makeText(
                    this,
                    "এই সোর্সে Skip/Seek সাপোর্ট নেই (Server Range সীমাবদ্ধতা)",
                    Toast.LENGTH_LONG
                ).show()
            }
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
            player.volume = 1f
        }

        resolvedFlag.set(false)
        updateResolvingStatus("লিংক বাতিল ($reason)। পরের লিংক খোঁজা হচ্ছে...")

        val nextIndex = sources.indices.firstOrNull { i ->
            i > currentSourceIndex && !ignoredUrls.contains(sources[i].url)
        }
        if (nextIndex != null) {
            startSource(nextIndex)
            return
        }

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
                controlsOverlay.visibility = View.GONE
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
