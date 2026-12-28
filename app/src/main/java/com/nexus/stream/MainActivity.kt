package com.nexus.stream

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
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
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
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
        var typeHint: String
    )

    private data class ProbeResult(
        val valid: Boolean,
        val finalUrl: String,
        val typeHint: String,
        val reason: String
    )

    private data class AudioOption(
        val label: String,
        val selected: Boolean,
        val mpIndex: Int? = null,
        val exoGroup: Tracks.Group? = null,
        val exoTrackIndex: Int? = null
    )

    private data class SubtitleOption(
        val label: String,
        val selected: Boolean,
        val action: String = "track",
        val mpIndex: Int? = null,
        val exoGroup: Tracks.Group? = null,
        val exoTrackIndex: Int? = null
    )

    private lateinit var root: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var playerView: PlayerView
    private lateinit var webView: WebView

    private var player: ExoPlayer? = null
    private var mediaPlayer: MediaPlayer? = null
    private var mpSurface: Surface? = null
    private var activeEngine = "none"
    private var pendingMpStart: (() -> Unit)? = null
    private var mpFallbackTried = false

    private lateinit var controlsRoot: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var titleMain: TextView
    private lateinit var titleSub: TextView
    private lateinit var centerRow: LinearLayout
    private lateinit var rewindBtn: SkipIconView
    private lateinit var playPauseBtn: PlayPauseIconView
    private lateinit var forwardBtn: SkipIconView
    private lateinit var centerSpinner: ProgressBar
    private lateinit var bottomBar: LinearLayout
    private lateinit var posText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var durText: TextView
    private lateinit var lockBtn: LinearLayout
    private lateinit var resizeBtn: LinearLayout
    private lateinit var sourceBtn: LinearLayout
    private lateinit var unlockOverlayBtn: TextView

    private lateinit var sourcesPanel: LinearLayout
    private lateinit var sourcesListLayout: LinearLayout
    private lateinit var subtitlesListLayout: LinearLayout
    private lateinit var applyBtn: TextView
    private lateinit var cancelBtn: TextView
    private var pendingSourceIndex = 0
    private var pendingSubtitle: SubtitleOption? = null

    private lateinit var audioPanel: LinearLayout
    private lateinit var audioListLayout: LinearLayout
    private lateinit var audioApplyBtn: TextView
    private lateinit var audioCancelBtn: TextView
    private var pendingAudioIndex = 0
    private var audioOptions: List<AudioOption> = emptyList()
    private var returnToSourcesAfterAudio = false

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
    private var webViewVisible = false
    private var resolvingActive = false
    private var resolveJob: Job? = null
    private var isUserSeeking = false
    private var resizeModeIndex = 0
    private var lastVideoW = 0
    private var lastVideoH = 0
    private var durationMs = 0L

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable {
        if (isPlayingNow() && !controlsLocked &&
            sourcesPanel.visibility != View.VISIBLE && audioPanel.visibility != View.VISIBLE
        ) {
            setControlsVisible(false)
        }
    }
    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgressUI()
            uiHandler.postDelayed(this, 300L)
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

        textureView = TextureView(this)
        textureView.visibility = View.GONE
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                val action = pendingMpStart
                pendingMpStart = null
                action?.invoke()
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
        root.addView(textureView, FrameLayout.LayoutParams(-1, -1))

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

        root.setOnClickListener {
            if (controlsLocked) {
                showUnlockHint()
                return@setOnClickListener
            }
            if (sourcesPanel.visibility == View.VISIBLE || audioPanel.visibility == View.VISIBLE) return@setOnClickListener
            setControlsVisible(!controlsVisible)
        }

        uiHandler.post(progressRunnable)

        currentPageUrl = initialUrl
        visitedUrls.add(initialUrl)
        startSource(0)
    }

    // ---------------- Engines ----------------

    private fun createExoPlayer(): ExoPlayer {
        val trackSelector = DefaultTrackSelector(this)
        val renderersFactory = DefaultRenderersFactory(this)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

        val p = ExoPlayer.Builder(this, renderersFactory)
            .setTrackSelector(trackSelector)
            .build()

        try {
            p.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
        } catch (_: Throwable) {}
        p.volume = 1f

        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> setBuffering(true)
                    Player.STATE_READY -> {
                        setBuffering(false)
                        val d = try { p.duration } catch (_: Throwable) { C.TIME_UNSET }
                        durationMs = d
                        val live = try { p.isCurrentMediaItemLive } catch (_: Throwable) { false }
                        if (d in 1..5000L && !live) {
                            rejectCurrentCandidate("খুব ছোট ভিডিও (অ্যাড/ভুল লিংক, duration=${d}ms)")
                            return
                        }
                        acceptPlayback()
                    }
                    Player.STATE_ENDED -> {
                        setBuffering(false)
                        playPauseBtn.setPlaying(false)
                        if (durationMs in 1..5000L) {
                            rejectCurrentCandidate("ভিডিও ১ সেকেন্ডেই শেষ")
                        }
                    }
                    else -> {}
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playPauseBtn.setPlaying(isPlaying)
                if (isPlaying) scheduleHideControls()
                else {
                    uiHandler.removeCallbacks(hideControlsRunnable)
                    if (!controlsLocked) setControlsVisible(true)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (activeEngine != "exo") return
                if (sourcesPanel.visibility == View.VISIBLE) refreshSourcesPanel()
                if (audioPanel.visibility == View.VISIBLE) {
                    collectExoAudioTracks()
                    refreshAudioPanel()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val codeName = error.errorCodeName
                val cause = error.cause?.message ?: error.message
                val src = sources.getOrNull(currentSourceIndex)
                if (src != null && activeEngine == "exo" && !mpFallbackTried) {
                    if (src.typeHint != "m3u8" && src.typeHint != "dash") {
                        mpFallbackTried = true
                        startMediaPlayer(src.url, src.headers)
                        return
                    }
                }
                rejectCurrentCandidate("Play failed: $codeName - $cause")
            }
        })
        return p
    }

    private fun startExoPlayback(url: String, typeHint: String, headers: Map<String, String>) {
        stopEngines()
        activeEngine = "exo"
        mpFallbackTried = false

        textureView.visibility = View.GONE
        playerView.visibility = View.VISIBLE

        val p = createExoPlayer()
        player = p
        playerView.player = p

        val dsf = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(25000)
            .setReadTimeoutMs(25000)

        val itemBuilder = MediaItem.Builder().setUri(url)
        val lower = url.lowercase()
        val isHls = typeHint == "m3u8" || lower.contains(".m3u8")
        val isDash = typeHint == "dash" || lower.contains(".mpd")

        val mediaSource = when {
            isHls -> {
                itemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                HlsMediaSource.Factory(dsf).createMediaSource(itemBuilder.build())
            }
            isDash -> {
                itemBuilder.setMimeType(MimeTypes.APPLICATION_MPD)
                DashMediaSource.Factory(dsf).createMediaSource(itemBuilder.build())
            }
            else -> ProgressiveMediaSource.Factory(dsf).createMediaSource(itemBuilder.build())
        }

        p.setMediaSource(mediaSource)
        p.prepare()
        p.playWhenReady = true
        p.volume = 1f
        setBuffering(true)
    }

    private fun startMediaPlayer(url: String, headers: Map<String, String>) {
        stopEngines()
        activeEngine = "mp"

        playerView.visibility = View.GONE
        textureView.visibility = View.VISIBLE

        val doStart = {
            try {
                val mp = MediaPlayer()
                mediaPlayer = mp
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
                mp.setVolume(1f, 1f)

                val st = textureView.surfaceTexture
                if (st != null) {
                    val surf = Surface(st)
                    mpSurface = surf
                    mp.setSurface(surf)
                }

                val headerMap = HashMap<String, String>()
                headers.forEach { (k, v) -> if (v.isNotBlank()) headerMap[k] = v }

                mp.setDataSource(this, Uri.parse(url), headerMap)

                mp.setOnPreparedListener { pl ->
                    val d = pl.duration.toLong()
                    durationMs = d
                    if (d in 1..5000L) {
                        rejectCurrentCandidate("MediaPlayer: ১ সেকেন্ডের ভিডিও/অ্যাড (duration=${d}ms)")
                        return@setOnPreparedListener
                    }
                    pl.start()
                    pl.setVolume(1f, 1f)
                    setBuffering(false)
                    acceptPlayback()
                    try {
                        val vw = pl.videoWidth
                        val vh = pl.videoHeight
                        if (vw > 0 && vh > 0) {
                            lastVideoW = vw
                            lastVideoH = vh
                            applyTextureTransform()
                        }
                    } catch (_: Throwable) {}
                }

                mp.setOnVideoSizeChangedListener { _, width, height ->
                    lastVideoW = width
                    lastVideoH = height
                    applyTextureTransform()
                }

                mp.setOnInfoListener { _, what, _ ->
                    when (what) {
                        MediaPlayer.MEDIA_INFO_BUFFERING_START -> setBuffering(true)
                        MediaPlayer.MEDIA_INFO_BUFFERING_END -> setBuffering(false)
                    }
                    true
                }

                mp.setOnSeekCompleteListener {
                    if (!isUserSeeking) updateProgressUI()
                }

                mp.setOnCompletionListener {
                    playPauseBtn.setPlaying(false)
                    setBuffering(false)
                    if (durationMs in 1..5000L) {
                        rejectCurrentCandidate("ভিডিও ১ সেকেন্ডেই শেষ")
                    }
                }

                mp.setOnErrorListener { _, what, extra ->
                    val src = sources.getOrNull(currentSourceIndex)
                    if (src != null && !mpFallbackTried) {
                        mpFallbackTried = true
                        startExoPlayback(url, src.typeHint, headers)
                    } else {
                        rejectCurrentCandidate("MediaPlayer error $what/$extra")
                    }
                    true
                }

                setBuffering(true)
                mp.prepareAsync()
            } catch (t: Throwable) {
                val src = sources.getOrNull(currentSourceIndex)
                if (src != null && !mpFallbackTried) {
                    mpFallbackTried = true
                    startExoPlayback(url, src.typeHint, headers)
                } else {
                    rejectCurrentCandidate("MP init failed: ${t.message}")
                }
            }
        }

        if (textureView.isAvailable) {
            doStart()
        } else {
            pendingMpStart = doStart
        }
    }

    private fun startPlaybackBestEngine(url: String, typeHint: String, headers: Map<String, String>) {
        mpFallbackTried = false
        if (typeHint == "dash" || typeHint == "m3u8") {
            startExoPlayback(url, typeHint, headers)
        } else {
            startMediaPlayer(url, headers)
        }
    }

    private fun stopEngines() {
        try {
            player?.stop()
            player?.release()
        } catch (_: Throwable) {}
        player = null

        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Throwable) {}
        mediaPlayer = null

        try {
            mpSurface?.release()
        } catch (_: Throwable) {}
        mpSurface = null

        activeEngine = "none"
        durationMs = 0L
    }

    private fun isPlayingNow(): Boolean {
        return when (activeEngine) {
            "mp" -> try { mediaPlayer?.isPlaying == true } catch (_: Throwable) { false }
            "exo" -> try { player?.isPlaying == true } catch (_: Throwable) { false }
            else -> false
        }
    }

    private fun applyTextureTransform() {
        if (lastVideoW <= 0 || lastVideoH <= 0) return
        val viewW = textureView.width.toFloat()
        val viewH = textureView.height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        val videoRatio = lastVideoW.toFloat() / lastVideoH.toFloat()
        val viewRatio = viewW / viewH
        val matrix = Matrix()

        when (resizeModeIndex) {
            0 -> {
                if (videoRatio > viewRatio) {
                    matrix.setScale(1f, (viewRatio / videoRatio), viewW / 2f, viewH / 2f)
                } else {
                    matrix.setScale((videoRatio / viewRatio), 1f, viewW / 2f, viewH / 2f)
                }
            }
            1 -> matrix.reset()
            2 -> {
                if (videoRatio > viewRatio) {
                    matrix.setScale((videoRatio / viewRatio), 1f, viewW / 2f, viewH / 2f)
                } else {
                    matrix.setScale(1f, (viewRatio / videoRatio), viewW / 2f, viewH / 2f)
                }
            }
        }
        textureView.setTransform(matrix)
    }

    // ---------------- Resolving Overlay ----------------

    private fun buildResolvingOverlay() {
        resolvingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#E6000000"))
            visibility = View.GONE
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#4B7BFF"))
        }
        resolvingOverlay.addView(spinner, LinearLayout.LayoutParams(dp(48), dp(48)))

        resolvingText = TextView(this).apply {
            text = "লিংক খোঁজা হচ্ছে..."
            setTextColor(Color.WHITE)
            textSize = 14f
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

    // ---------------- CloudStream-like Controls ----------------

    private fun gradientScrim(topToBottom: Boolean): GradientDrawable {
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, if (topToBottom) {
            intArrayOf(Color.parseColor("#B3000000"), Color.parseColor("#00000000"))
        } else {
            intArrayOf(Color.parseColor("#00000000"), Color.parseColor("#CC000000"))
        })
    }

    private fun buildPlayerControls() {
        controlsRoot = FrameLayout(this)
        root.addView(controlsRoot, FrameLayout.LayoutParams(-1, -1))
        controlsRoot.setOnClickListener {
            if (!controlsLocked) setControlsVisible(!controlsVisible)
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = gradientScrim(true)
            setPadding(dp(12), dp(10), dp(12), dp(24))
        }
        topBar.addView(TextView(this).apply {
            text = "←"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(4), dp(16), dp(4))
            setOnClickListener { finish() }
        })

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        titleMain = TextView(this).apply {
            text = movieTitle
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        titleSub = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#CCCCCC"))
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(titleMain)
        titleCol.addView(titleSub)
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(View(this), LinearLayout.LayoutParams(dp(48), dp(1)))

        controlsRoot.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        centerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        rewindBtn = SkipIconView(this, forward = false, seconds = 10).apply {
            setOnClickListener { seekBy(-10_000L) }
        }
        centerRow.addView(rewindBtn, LinearLayout.LayoutParams(dp(72), dp(72)).apply {
            rightMargin = dp(28)
        })

        val playContainer = FrameLayout(this)
        playPauseBtn = PlayPauseIconView(this).apply {
            setOnClickListener { togglePlayPause() }
        }
        playContainer.addView(playPauseBtn, FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER))

        centerSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.parseColor("#4B7BFF"))
            visibility = View.GONE
        }
        playContainer.addView(centerSpinner, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
        centerRow.addView(playContainer)

        forwardBtn = SkipIconView(this, forward = true, seconds = 10).apply {
            setOnClickListener { seekBy(10_000L) }
        }
        centerRow.addView(forwardBtn, LinearLayout.LayoutParams(dp(72), dp(72)).apply {
            leftMargin = dp(28)
        })

        controlsRoot.addView(centerRow, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradientScrim(false)
            setPadding(dp(16), dp(28), dp(16), dp(10))
        }

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        posText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, dp(10), 0)
        }
        seekBar = SeekBar(this).apply {
            progressDrawable = buildThinSeekBarDrawable()
            thumb = buildSmallThumbDrawable()
            splitTrack = false
            minHeight = dp(32)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && durationMs > 0) {
                        posText.text = formatTime(durationMs * progress / 1000L)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isUserSeeking = true
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isUserSeeking = false
                    if (durationMs > 0 && sb != null) {
                        val target = durationMs * sb.progress / 1000L
                        seekTo(target)
                    }
                    scheduleHideControls()
                }
            })
        }
        seekRow.addView(posText)
        seekRow.addView(seekBar, LinearLayout.LayoutParams(0, dp(36), 1f))
        durText = TextView(this).apply {
            text = "00:00"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), 0, 0, 0)
        }
        seekRow.addView(durText)
        bottomBar.addView(seekRow)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }

        lockBtn = buildBottomAction("🔒", "Lock") { toggleLock() }
        actionRow.addView(lockBtn, LinearLayout.LayoutParams(0, dp(48), 1f))

        resizeBtn = buildBottomAction("⛶", "Resize") { cycleResizeMode() }
        actionRow.addView(resizeBtn, LinearLayout.LayoutParams(0, dp(48), 1f))

        sourceBtn = buildBottomAction("☰", "Source") { openSourcesPanel() }
        actionRow.addView(sourceBtn, LinearLayout.LayoutParams(0, dp(48), 1f))

        bottomBar.addView(actionRow)
        controlsRoot.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        unlockOverlayBtn = TextView(this).apply {
            text = "🔒  Unlock"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(20), dp(10), dp(20), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#AA000000"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#66FFFFFF"))
            }
            visibility = View.GONE
            setOnClickListener {
                controlsLocked = false
                visibility = View.GONE
                setControlsVisible(true)
            }
        }
        root.addView(unlockOverlayBtn, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
    }

    private fun buildBottomAction(icon: String, label: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
            addView(TextView(this@PlayerActivity).apply {
                text = icon
                textSize = 18f
                setTextColor(Color.WHITE)
                includeFontPadding = false
            })
            addView(TextView(this@PlayerActivity).apply {
                text = label
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(dp(8), 0, 0, 0)
            })
        }
    }

    private fun buildThinSeekBarDrawable(): Drawable {
        val track = GradientDrawable().apply {
            setColor(Color.parseColor("#55FFFFFF"))
            cornerRadius = dp(2).toFloat()
            setSize(0, dp(4))
        }
        val progress = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(2).toFloat()
            setSize(0, dp(4))
        }
        return LayerDrawable(arrayOf(track, ClipDrawable(progress, Gravity.LEFT, ClipDrawable.HORIZONTAL)))
    }

    private fun buildSmallThumbDrawable(): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.WHITE)
        setSize(dp(16), dp(16))
    }

    private inner class SkipIconView(
        context: Context,
        private val forward: Boolean,
        private val seconds: Int
    ) : View(context) {
        private val strokeW = dp(2).toFloat()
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
            textSize = dp(14).toFloat()
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#33000000")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            canvas.drawCircle(cx, cy, dp(28).toFloat(), bgPaint)

            val r = dp(22).toFloat()
            val rect = RectF(cx - r, cy - r, cx + r, cy + r)

            val startAngle = if (forward) -50f else -130f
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
            val size = dp(8).toFloat()

            val path = android.graphics.Path()
            path.moveTo(ex + dirX * size, ey + dirY * size)
            path.lineTo(ex + perpX * size * 0.8f, ey + perpY * size * 0.8f)
            path.lineTo(ex - perpX * size * 0.8f, ey - perpY * size * 0.8f)
            path.close()
            canvas.drawPath(path, arrowPaint)

            val text = seconds.toString()
            val bounds = Rect()
            textPaint.getTextBounds(text, 0, text.length, bounds)
            canvas.drawText(text, cx, cy - bounds.exactCenterY() - dp(1), textPaint)
        }
    }

    private inner class PlayPauseIconView(context: Context) : View(context) {
        private var playing = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#33000000")
            style = Paint.Style.FILL
        }

        fun setPlaying(isPlaying: Boolean) {
            if (playing != isPlaying) {
                playing = isPlaying
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            canvas.drawCircle(cx, cy, dp(28).toFloat(), bgPaint)

            if (playing) {
                val barW = dp(7).toFloat()
                val barH = dp(26).toFloat()
                val gap = dp(8).toFloat()
                val left = cx - gap / 2f - barW
                val top = cy - barH / 2f
                val rectL = RectF(left, top, left + barW, top + barH)
                val rectR = RectF(cx + gap / 2f, top, cx + gap / 2f + barW, top + barH)
                canvas.drawRoundRect(rectL, dp(2).toFloat(), dp(2).toFloat(), paint)
                canvas.drawRoundRect(rectR, dp(2).toFloat(), dp(2).toFloat(), paint)
            } else {
                val size = dp(24).toFloat()
                val path = android.graphics.Path()
                val left = cx - size * 0.42f
                val right = cx + size * 0.58f
                val top = cy - size * 0.55f
                val bottom = cy + size * 0.55f
                path.moveTo(left, top)
                path.lineTo(right, cy)
                path.lineTo(left, bottom)
                path.close()
                canvas.drawPath(path, paint)
            }
        }
    }

    private fun toggleLock() {
        controlsLocked = !controlsLocked
        if (controlsLocked) {
            setControlsVisible(false)
            showUnlockHint()
        } else {
            unlockOverlayBtn.visibility = View.GONE
            setControlsVisible(true)
        }
    }

    private fun showUnlockHint() {
        if (!controlsLocked) return
        unlockOverlayBtn.visibility = View.VISIBLE
        unlockOverlayBtn.bringToFront()
        uiHandler.postDelayed({
            if (controlsLocked) unlockOverlayBtn.visibility = View.GONE
        }, 2500L)
    }

    // ---------------- Sources / Subtitles Panel ----------------

    private fun buildSourcesPanel() {
        sourcesPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F7050505"))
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
        leftHeader.addView(TextView(this).apply {
            text = "   Profile 1  ⚙"
            textSize = 14f
            setTextColor(Color.parseColor("#CCCCCC"))
            setPadding(dp(4), dp(6), dp(8), dp(6))
            setOnClickListener { openAudioPanelFromSources() }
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
            text = "   Auto  ⚙"
            textSize = 14f
            setTextColor(Color.parseColor("#CCCCCC"))
            setPadding(dp(4), dp(6), dp(8), dp(6))
            setOnClickListener {
                val first = findFirstAvailableSubtitle()
                if (first != null) {
                    pendingSubtitle = first
                    refreshSourcesPanel()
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
        applySubtitleSelection(pendingSubtitle)
        val targetSource = pendingSourceIndex
        val sourceChanged = targetSource != currentSourceIndex
        closeSourcesPanel()
        if (sourceChanged && targetSource in sources.indices) {
            startSource(targetSource)
        }
    }

    private fun applySubtitleSelection(sub: SubtitleOption?) {
        if (activeEngine == "mp") {
            val mp = mediaPlayer ?: return
            try {
                if (sub == null || sub.action == "none") {
                    val info = mp.trackInfo
                    for ((idx, ti) in info.withIndex()) {
                        if (isTextTrack(ti)) deselectMpTrack(idx)
                    }
                } else if (sub.mpIndex != null) {
                    selectMpTrack(sub.mpIndex)
                }
            } catch (_: Throwable) {}
            return
        }

        if (activeEngine == "exo") {
            val p = player ?: return
            try {
                val builder = p.trackSelectionParameters.buildUpon()
                builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
                if (sub != null && sub.exoGroup != null && sub.exoTrackIndex != null && sub.action == "track") {
                    builder.addOverride(TrackSelectionOverride(sub.exoGroup.mediaTrackGroup, sub.exoTrackIndex))
                }
                p.trackSelectionParameters = builder.build()
            } catch (_: Throwable) {}
        }
    }

    private fun findFirstAvailableSubtitle(): SubtitleOption? {
        if (activeEngine == "mp") {
            val mp = mediaPlayer ?: return null
            return try {
                for ((idx, ti) in mp.trackInfo.withIndex()) {
                    if (isTextTrack(ti)) {
                        val lang = formatLanguageRaw(ti.language ?: "")
                        return SubtitleOption(lang.ifBlank { "Subtitle" }, true, "track", mpIndex = idx)
                    }
                }
                null
            } catch (_: Throwable) { null }
        } else if (activeEngine == "exo") {
            val p = player ?: return null
            return try {
                for (g in p.currentTracks.groups) {
                    if (g.type == C.TRACK_TYPE_TEXT && g.length > 0) {
                        val f = g.getTrackFormat(0)
                        return SubtitleOption(
                            formatLanguage(f).ifBlank { "Subtitle" },
                            true,
                            "track",
                            exoGroup = g,
                            exoTrackIndex = 0
                        )
                    }
                }
                null
            } catch (_: Throwable) { null }
        }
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

        val embedded = collectEmbeddedSubtitles()
        val currentSelected = embedded.firstOrNull { it.selected }

        if (pendingSubtitle == null) {
            pendingSubtitle = currentSelected ?: SubtitleOption("No Subtitles", true, "none")
        }

        val noneOption = SubtitleOption("No Subtitles", pendingSubtitle?.action == "none", "none")

        subtitlesListLayout.addView(TextView(this).apply {
            val isSel = pendingSubtitle?.action == "none"
            text = (if (isSel) "✓   " else "      ") + "No Subtitles"
            setTextColor(if (isSel) Color.WHITE else Color.parseColor("#CCCCCC"))
            textSize = 16f
            setTypeface(null, if (isSel) Typeface.BOLD else Typeface.NORMAL)
            setPadding(dp(4), dp(12), dp(4), dp(12))
            setOnClickListener {
                pendingSubtitle = noneOption
                refreshSourcesPanel()
            }
        })

        for (e in embedded) {
            val isSel = (pendingSubtitle?.mpIndex != null && pendingSubtitle?.mpIndex == e.mpIndex) ||
                (pendingSubtitle?.exoGroup != null && pendingSubtitle?.exoGroup == e.exoGroup &&
                    pendingSubtitle?.exoTrackIndex == e.exoTrackIndex)
            subtitlesListLayout.addView(TextView(this).apply {
                text = (if (isSel) "✓   " else "      ") + e.label
                setTextColor(if (isSel) Color.WHITE else Color.parseColor("#CCCCCC"))
                textSize = 16f
                setTypeface(null, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(4), dp(12), dp(4), dp(12))
                setOnClickListener {
                    pendingSubtitle = e.copy(selected = true, action = "track")
                    refreshSourcesPanel()
                }
            })
        }

        val placeholders = listOf(
            "Load from file" to "load_file",
            "Load from Internet" to "load_internet",
            "Load first available" to "first_available"
        )
        for ((label, action) in placeholders) {
            subtitlesListLayout.addView(TextView(this).apply {
                text = "+   $label"
                setTextColor(Color.parseColor("#AAAAAA"))
                textSize = 16f
                setPadding(dp(4), dp(12), dp(4), dp(12))
                setOnClickListener {
                    if (action == "first_available") {
                        val first = findFirstAvailableSubtitle()
                        if (first != null) {
                            pendingSubtitle = first
                            refreshSourcesPanel()
                        } else {
                            Toast.makeText(this@PlayerActivity, "কোনো সাবটাইটেল নেই", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        Toast.makeText(this@PlayerActivity, "$label এখনো সাপোর্টেড নয়", Toast.LENGTH_SHORT).show()
                    }
                }
            })
        }
    }

    private fun collectEmbeddedSubtitles(): List<SubtitleOption> {
        val list = mutableListOf<SubtitleOption>()
        if (activeEngine == "mp") {
            val mp = mediaPlayer ?: return list
            try {
                for ((idx, ti) in mp.trackInfo.withIndex()) {
                    if (isTextTrack(ti)) {
                        val lang = formatLanguageRaw(ti.language ?: "")
                        list.add(
                            SubtitleOption(
                                label = lang.ifBlank { "Subtitle" },
                                selected = false,
                                action = "track",
                                mpIndex = idx
                            )
                        )
                    }
                }
            } catch (_: Throwable) {}
        } else if (activeEngine == "exo") {
            val p = player ?: return list
            try {
                for (g in p.currentTracks.groups) {
                    if (g.type == C.TRACK_TYPE_TEXT) {
                        for (i in 0 until g.length) {
                            val f = g.getTrackFormat(i)
                            val lang = formatLanguage(f).ifBlank { "Subtitle" }
                            list.add(
                                SubtitleOption(
                                    label = lang,
                                    selected = g.isTrackSelected(i),
                                    action = "track",
                                    exoGroup = g,
                                    exoTrackIndex = i
                                )
                            )
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        return list
    }

    private fun isTextTrack(ti: MediaPlayer.TrackInfo): Boolean {
        return try {
            ti.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT ||
                ti.trackType == 4
        } catch (_: Throwable) { false }
    }

    // ---------------- Audio Tracks Panel ----------------

    private fun buildAudioPanel() {
        audioPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F7050505"))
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
            textSize = 26f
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
            textSize = 15f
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
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(24), dp(12), dp(24), dp(12))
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
        collectCurrentAudioTracks()
        pendingAudioIndex = audioOptions.indexOfFirst { it.selected }.let { if (it < 0) 0 else it }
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

    private fun collectCurrentAudioTracks() {
        when (activeEngine) {
            "mp" -> collectMpAudioTracks()
            "exo" -> collectExoAudioTracks()
            else -> audioOptions = emptyList()
        }
    }

    private fun collectMpAudioTracks() {
        val mp = mediaPlayer ?: run { audioOptions = emptyList(); return }
        val list = mutableListOf<AudioOption>()
        try {
            for ((idx, ti) in mp.trackInfo.withIndex()) {
                if (ti.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                    val mime = try { ti.format?.getString(MediaFormat.KEY_MIME) ?: "" } catch (_: Throwable) { "" }
                    val channels = try { ti.format?.getInteger(MediaFormat.KEY_CHANNEL_COUNT) ?: 0 } catch (_: Throwable) { 0 }
                    val label = buildAudioLabel(ti.language ?: "", channels, mime)
                    list.add(AudioOption(label, list.isEmpty(), mpIndex = idx))
                }
            }
        } catch (_: Throwable) {}
        audioOptions = list
    }

    private fun collectExoAudioTracks() {
        val p = player ?: run { audioOptions = emptyList(); return }
        val list = mutableListOf<AudioOption>()
        try {
            for (g in p.currentTracks.groups) {
                if (g.type == C.TRACK_TYPE_AUDIO) {
                    for (i in 0 until g.length) {
                        val f = g.getTrackFormat(i)
                        val label = buildAudioLabel(f.language ?: "", f.channelCount, f.sampleMimeType ?: "")
                        list.add(AudioOption(label, g.isTrackSelected(i), exoGroup = g, exoTrackIndex = i))
                    }
                }
            }
        } catch (_: Throwable) {}
        audioOptions = list
    }

    private fun refreshAudioPanel() {
        audioListLayout.removeAllViews()
        if (audioOptions.isEmpty()) {
            audioListLayout.addView(TextView(this).apply {
                text = "Audio track লোড হচ্ছে..."
                setTextColor(Color.parseColor("#AAAAAA"))
                textSize = 16f
                setPadding(dp(4), dp(20), dp(4), dp(20))
            })
            return
        }
        if (pendingAudioIndex !in audioOptions.indices) pendingAudioIndex = 0

        for ((idx, item) in audioOptions.withIndex()) {
            val isSel = idx == pendingAudioIndex
            audioListLayout.addView(TextView(this).apply {
                text = (if (isSel) "✓   " else "      ") + item.label
                setTextColor(if (isSel) Color.WHITE else Color.parseColor("#AAAAAA"))
                textSize = 17f
                setTypeface(null, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                setPadding(dp(4), dp(14), dp(4), dp(14))
                setOnClickListener {
                    pendingAudioIndex = idx
                    refreshAudioPanel()
                }
            })
        }
    }

    private fun applyAudioSelection() {
        if (pendingAudioIndex !in audioOptions.indices) {
            closeAudioPanel()
            return
        }
        val opt = audioOptions[pendingAudioIndex]

        if (activeEngine == "mp") {
            val mp = mediaPlayer
            if (mp != null && opt.mpIndex != null) {
                val wasPlaying = try { mp.isPlaying } catch (_: Throwable) { true }
                try { if (wasPlaying) mp.pause() } catch (_: Throwable) {}
                val ok = selectMpTrack(opt.mpIndex)
                try {
                    mp.setVolume(1f, 1f)
                    if (wasPlaying) mp.start()
                } catch (_: Throwable) {}
                Toast.makeText(
                    this,
                    if (ok) "Audio: ${opt.label}" else "Audio switch ব্যর্থ",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else if (activeEngine == "exo") {
            val p = player
            if (p != null && opt.exoGroup != null && opt.exoTrackIndex != null) {
                try {
                    val builder = p.trackSelectionParameters.buildUpon()
                    builder.clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    builder.addOverride(TrackSelectionOverride(opt.exoGroup.mediaTrackGroup, opt.exoTrackIndex))
                    p.trackSelectionParameters = builder.build()
                    p.volume = 1f
                    Toast.makeText(this, "Audio: ${opt.label}", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {}
            }
        }
        closeAudioPanel()
    }

    private fun selectMpTrack(index: Int): Boolean {
        val mp = mediaPlayer ?: return false
        return try {
            val m = MediaPlayer::class.java.getDeclaredMethod("selectTrack", Int::class.javaPrimitiveType)
            m.isAccessible = true
            m.invoke(mp, index)
            true
        } catch (_: Throwable) {
            try {
                mp.selectTrack(index)
                true
            } catch (_: Throwable) { false }
        }
    }

    private fun deselectMpTrack(index: Int): Boolean {
        val mp = mediaPlayer ?: return false
        return try {
            val m = MediaPlayer::class.java.getDeclaredMethod("deselectTrack", Int::class.javaPrimitiveType)
            m.isAccessible = true
            m.invoke(mp, index)
            true
        } catch (_: Throwable) {
            try {
                mp.deselectTrack(index)
                true
            } catch (_: Throwable) { false }
        }
    }

    private fun buildAudioLabel(langRaw: String, channels: Int, mime: String): String {
        val lang = formatLanguageRaw(langRaw)
        val ch = formatChannels(channels)
        val codec = formatCodec(mime)
        val parts = mutableListOf<String>()
        if (lang.isNotBlank()) parts.add(lang)
        if (ch.isNotBlank()) parts.add(ch)
        if (codec.isNotBlank()) parts.add(codec)
        return parts.joinToString(" • ").ifBlank { "Audio" }
    }

    private fun formatLanguageRaw(rawLang: String): String {
        val raw = rawLang.lowercase()
        return when (raw) {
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
            else -> if (raw.isNotBlank()) raw.uppercase() else ""
        }
    }

    private fun formatChannels(count: Int): String = when (count) {
        1 -> "Mono"
        2 -> "2.0"
        6 -> "5.1"
        8 -> "7.1"
        else -> if (count > 0) "${count}ch" else ""
    }

    private fun formatCodec(mimeRaw: String): String {
        val m = mimeRaw.lowercase()
        return when {
            m.contains("eac3") || m.contains("eac-3") -> "E-AC3"
            m.contains("ac3") || m.contains("ac-3") -> "AC3"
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

    private fun formatLanguage(f: Format): String {
        val mapped = formatLanguageRaw(f.language ?: "")
        if (mapped.isNotBlank()) return mapped
        if (!f.label.isNullOrBlank()) return f.label!!
        return "Undefined"
    }

    private fun cycleResizeMode() {
        resizeModeIndex = (resizeModeIndex + 1) % 3
        val label = when (resizeModeIndex) {
            0 -> "Fit"
            1 -> "Fill"
            else -> "Zoom"
        }
        if (activeEngine == "exo") {
            val mode = when (resizeModeIndex) {
                0 -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                else -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            }
            playerView.resizeMode = mode
        } else if (activeEngine == "mp") {
            applyTextureTransform()
        }
        Toast.makeText(this, "Resize: $label", Toast.LENGTH_SHORT).show()
        scheduleHideControls()
    }

    private fun togglePlayPause() {
        if (activeEngine == "mp") {
            val mp = mediaPlayer ?: return
            try {
                if (mp.isPlaying) {
                    mp.pause()
                    playPauseBtn.setPlaying(false)
                } else {
                    mp.start()
                    mp.setVolume(1f, 1f)
                    playPauseBtn.setPlaying(true)
                }
            } catch (_: Throwable) {}
        } else if (activeEngine == "exo") {
            val p = player ?: return
            try {
                if (p.isPlaying) p.pause() else {
                    p.play()
                    p.volume = 1f
                }
            } catch (_: Throwable) {}
        }
        scheduleHideControls()
    }

    private fun seekBy(deltaMs: Long) {
        seekTo((currentPositionMs() + deltaMs).coerceAtLeast(0L))
        scheduleHideControls()
    }

    private fun currentPositionMs(): Long {
        return when (activeEngine) {
            "mp" -> try { mediaPlayer?.currentPosition?.toLong() ?: 0L } catch (_: Throwable) { 0L }
            "exo" -> try { player?.currentPosition ?: 0L } catch (_: Throwable) { 0L }
            else -> 0L
        }
    }

    private fun seekTo(targetMs: Long) {
        if (activeEngine == "mp") {
            val mp = mediaPlayer ?: return
            try {
                val dur = mp.duration.toLong()
                val t = if (dur > 0) targetMs.coerceIn(0L, dur) else targetMs.coerceAtLeast(0L)
                mp.seekTo(t, MediaPlayer.SEEK_CLOSEST)
                posText.text = formatTime(t)
                if (durationMs > 0) {
                    seekBar.progress = ((t * 1000L) / durationMs).toInt().coerceIn(0, 1000)
                }
            } catch (_: Throwable) {}
        } else if (activeEngine == "exo") {
            val p = player ?: return
            try {
                val dur = p.duration
                val t = if (dur > 0 && dur != C.TIME_UNSET) targetMs.coerceIn(0L, dur) else targetMs.coerceAtLeast(0L)
                p.seekTo(t)
                posText.text = formatTime(t)
                if (durationMs > 0) {
                    seekBar.progress = ((t * 1000L) / durationMs).toInt().coerceIn(0, 1000)
                }
            } catch (_: Throwable) {}
        }
    }

    private fun updateProgressUI() {
        if (activeEngine == "none") return

        var pos = 0L
        var dur = durationMs

        if (activeEngine == "mp") {
            val mp = mediaPlayer ?: return
            try {
                pos = mp.currentPosition.toLong().coerceAtLeast(0L)
                val d = mp.duration.toLong()
                if (d > 0) dur = d
            } catch (_: Throwable) {}
        } else if (activeEngine == "exo") {
            val p = player ?: return
            try {
                pos = p.currentPosition.coerceAtLeast(0L)
                val d = p.duration
                if (d > 0 && d != C.TIME_UNSET) dur = d
            } catch (_: Throwable) {}
        }

        if (dur > 0) durationMs = dur

        if (!isUserSeeking) {
            posText.text = formatTime(pos)
            durText.text = formatTime(dur)
            if (dur > 0) {
                val prog = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                seekBar.progress = prog
            }
        }
    }

    private fun setBuffering(buffering: Boolean) {
        runOnUiThread {
            centerSpinner.visibility = if (buffering) View.VISIBLE else View.GONE
            playPauseBtn.visibility = if (buffering) View.GONE else View.VISIBLE
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        if (sourcesPanel.visibility == View.VISIBLE || audioPanel.visibility == View.VISIBLE) return
        controlsRoot.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) scheduleHideControls() else uiHandler.removeCallbacks(hideControlsRunnable)
    }

    private fun scheduleHideControls() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        if (isPlayingNow() && !controlsLocked &&
            sourcesPanel.visibility != View.VISIBLE && audioPanel.visibility != View.VISIBLE
        ) {
            uiHandler.postDelayed(hideControlsRunnable, 3500L)
        }
    }

    private fun acceptPlayback() {
        runOnUiThread {
            // Duration check again before accepting
            val currentDur = when (activeEngine) {
                "mp" -> try { mediaPlayer?.duration?.toLong() ?: 0L } catch (_: Throwable) { 0L }
                "exo" -> try { player?.duration ?: 0L } catch (_: Throwable) { 0L }
                else -> 0L
            }
            if (currentDur in 1..5000L) {
                rejectCurrentCandidate("১ সেকেন্ডের ভিডিও/অ্যাড বাতিল")
                return@runOnUiThread
            }

            resolvingActive = false
            resolvingOverlay.visibility = View.GONE
            webView.visibility = View.GONE
            controlsRoot.visibility = View.VISIBLE
            playPauseBtn.setPlaying(true)
            playPauseBtn.visibility = View.VISIBLE
            if (!controlsLocked) setControlsVisible(true)

            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
                    Toast.makeText(this, "Media volume 0 — ভলিউম বাড়ান", Toast.LENGTH_LONG).show()
                }
            } catch (_: Throwable) {}
        }
    }

    private fun startSource(index: Int) {
        if (index !in sources.indices) return
        currentSourceIndex = index
        pendingSourceIndex = index
        pendingSubtitle = null

        val src = sources[index]
        resolveJob?.cancel()
        resolvedFlag.set(false)
        currentPageUrl = src.url

        stopEngines()

        runOnUiThread {
            resolvingOverlay.visibility = View.VISIBLE
            resolvingOverlay.bringToFront()
            resolvingText.text = "লিংক যাচাই হচ্ছে...\n${src.name}"
            controlsRoot.visibility = View.GONE
            unlockOverlayBtn.visibility = View.GONE
            playPauseBtn.setPlaying(false)
            titleMain.text = movieTitle.ifBlank { src.name }
            titleSub.text = src.name
            durationMs = 0L
            posText.text = "00:00"
            durText.text = "00:00"
            seekBar.progress = 0
        }

        resolveJob = lifecycleScope.launch {
            val probed = withContext(Dispatchers.IO) {
                validateCandidate(src.url, src.headers)
            }

            if (probed.valid) {
                currentCandidateUrl = probed.finalUrl
                src.typeHint = probed.typeHint
                startPlaybackBestEngine(probed.finalUrl, probed.typeHint, src.headers)
            } else {
                val pageUrl = probed.finalUrl.ifBlank { src.url }
                currentPageUrl = pageUrl
                val nextHeaders = HashMap(src.headers)
                nextHeaders["Referer"] = pageUrl
                startWebViewResolve(pageUrl, nextHeaders)
            }
        }
    }

    // ---------------- Probing / WebView resolving ----------------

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

                if (totalSize in 1..2_000_000L) {
                    ignoredUrls.add(url)
                    return ProbeResult(false, finalUrl, "", "file too small ($totalSize bytes)")
                }

                if (ct.contains("text/html") || ct.contains("application/json") ||
                    ct.contains("text/plain") || ct.contains("application/xml")
                ) {
                    if (!ct.contains("mpegurl") && !ct.contains("dash+xml")) {
                        return ProbeResult(false, finalUrl, "html", "HTML/JSON response")
                    }
                }

                val bytes = readMaxBytes(resp.body?.byteStream(), 65536)
                val text = String(bytes, Charsets.UTF_8)
                val trimmed = text.trimStart()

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

                if (trimmed.startsWith("#EXTM3U") || ct.contains("mpegurl") || finalUrl.lowercase().contains(".m3u8")) {
                    if (!trimmed.startsWith("#EXTM3U") && !ct.contains("mpegurl")) {
                        return ProbeResult(false, finalUrl, "m3u8", "not playlist")
                    }
                    if (!isPlaylistUsable(text)) {
                        return ProbeResult(false, finalUrl, "m3u8", "short playlist")
                    }
                    return ProbeResult(true, finalUrl, "m3u8", "HLS ok")
                }

                if (trimmed.contains("<MPD", true) || ct.contains("dash+xml")) {
                    return ProbeResult(true, finalUrl, "dash", "DASH ok")
                }

                val magicType = detectMagicType(bytes)
                if (magicType != null) {
                    return ProbeResult(true, finalUrl, magicType, "magic $magicType")
                }

                val looksVideo = ct.contains("video/") || ct.contains("matroska") ||
                    ct.contains("octet-stream") || isVideoExt(finalUrl) || isVideoExt(url)

                if (looksVideo) {
                    return ProbeResult(true, finalUrl, "video", "video ok")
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
            l.contains("googlesyndication") || l.contains("adsystem")
        ) return true
        if (l.contains("/preview") || l.contains("/sample") || l.contains("ad.mp4") ||
            l.contains("ads.mp4") || l.contains("/ad/") || l.contains("intro.mp4") ||
            l.contains("promo.") || l.contains("trailer.") || l.contains("1s.mp4")
        ) return true
        if (l.contains("index1.") || l.contains("index.html") || l.contains("/dir/")) return true
        // .ts fragmented segments (not master m3u8) ignore
        if (l.endsWith(".ts") && !l.contains(".m3u8")) return true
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
        } catch (_: Throwable) { null }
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
                    if (check.valid) onMediaFound(check.finalUrl, check.typeHint, hdrs)
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url?.toString()
                if (!u.isNullOrBlank() && isCandidateMediaUrl(u)) {
                    val hdrs = HashMap<String, String>()
                    try { request.requestHeaders?.forEach { (k, v) -> hdrs[k] = v } } catch (_: Throwable) {}
                    if (inFlightChecks.add(u)) {
                        lifecycleScope.launch {
                            try {
                                val check = withContext(Dispatchers.IO) { validateCandidate(u, hdrs) }
                                if (check.valid) onMediaFound(check.finalUrl, check.typeHint, hdrs)
                            } finally { inFlightChecks.remove(u) }
                        }
                    }
                }
                return null
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                if (isCandidateMediaUrl(u)) {
                    val hdrs = HashMap<String, String>()
                    try { request.requestHeaders?.forEach { (k, v) -> hdrs[k] = v } } catch (_: Throwable) {}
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
                updateResolvingStatus("পেজ লোড হয়েছে: ${hostOf(page)} — লিংক খোঁজা হচ্ছে...")
                view?.postDelayed({ autoClickAndExtract(page, 0) }, 1200L)
                view?.postDelayed({ extractFromWebView(page) }, 2200L)
                view?.postDelayed({ autoClickAndExtract(page, 1) }, 4000L)
                view?.postDelayed({ extractFromWebView(page) }, 5200L)
                view?.postDelayed({ autoClickAndExtract(page, 2) }, 7600L)
                view?.postDelayed({ extractFromWebView(page) }, 9800L)
            }
        }
    }

    private fun updateResolvingStatus(msg: String) {
        runOnUiThread { resolvingText.text = msg }
    }

    private fun hostOf(url: String): String {
        return try {
            val u = Uri.parse(url)
            val host = u.host ?: return url.take(40)
            val path = u.path ?: ""
            val p = if (path.length > 20) path.substring(0, 20) + "..." else path
            "$host$p"
        } catch (_: Throwable) { url.take(40) }
    }

    private fun startWebViewResolve(url: String, headers: Map<String, String>) {
        resolvingActive = true
        runOnUiThread {
            resolvingOverlay.visibility = View.VISIBLE
            resolvingOverlay.bringToFront()
            resolvingText.text = "ওয়েবপেজ লোড হচ্ছে: ${hostOf(url)}"
            webView.visibility = if (webViewVisible) View.VISIBLE else View.GONE
            controlsRoot.visibility = View.GONE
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
                webView.postDelayed({ extractFromWebView(pageUrl) }, 2000L)
                webView.postDelayed({ autoClickAndExtract(pageUrl, step + 1) }, 4000L)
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
        sources.getOrNull(currentSourceIndex)?.typeHint = typeHint

        val base = HashMap(sources.getOrNull(currentSourceIndex)?.headers ?: HashMap())
        base.putAll(extraHeaders)
        val ua = try { webView.settings.userAgentString } catch (_: Throwable) { null }
        if (!ua.isNullOrBlank() && !base.containsKey("User-Agent")) base["User-Agent"] = ua
        val cookie = getCookieSafe(url)
        if (!cookie.isNullOrBlank() && !base.containsKey("Cookie")) base["Cookie"] = cookie
        val pageCookie = getCookieSafe(currentPageUrl)
        if (!pageCookie.isNullOrBlank()) {
            val existing = base["Cookie"]
            base["Cookie"] = if (existing.isNullOrBlank()) pageCookie else "$existing; $pageCookie"
        }
        if (!base.containsKey("Referer")) {
            base["Referer"] = currentPageUrl.ifBlank { url }
        }
        if (!base.containsKey("Origin")) {
            try {
                val u = Uri.parse(currentPageUrl.ifBlank { url })
                if (u.scheme != null && u.host != null) base["Origin"] = "${u.scheme}://${u.host}"
            } catch (_: Throwable) {}
        }

        runOnUiThread {
            webView.stopLoading()
            webView.visibility = View.GONE
            resolvingOverlay.visibility = View.GONE
            controlsRoot.visibility = View.VISIBLE
            webViewVisible = false
            webToggleBtn.text = "ওয়েবপেজ দেখুন"
            startPlaybackBestEngine(url, typeHint, base)
        }
    }

    private fun rejectCurrentCandidate(reason: String) {
        val badUrl = currentCandidateUrl
        if (badUrl.isNotBlank()) ignoredUrls.add(badUrl)

        stopEngines()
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
                controlsRoot.visibility = View.GONE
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
        try {
            if (activeEngine == "mp" && mediaPlayer?.isPlaying == true) mediaPlayer?.pause()
            else if (activeEngine == "exo" && player?.isPlaying == true) player?.pause()
        } catch (_: Throwable) {}
        try { webView.onPause() } catch (_: Throwable) {}
    }

    override fun onResume() {
        super.onResume()
        try { webView.onResume() } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacksAndMessages(null)
        stopEngines()
        try {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.destroy()
        } catch (_: Throwable) {}
    }
}
