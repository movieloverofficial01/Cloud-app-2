package com.nexus.stream

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.SearchResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections

class MainActivity : AppCompatActivity() {
    private lateinit var pm: PluginManager
    private lateinit var contentContainer: FrameLayout
    private lateinit var bottomNav: LinearLayout
    private lateinit var searchAdapter: SearchAdapter

    private var currentTab = "ext"
    private var openedRepoUrl: String? = null
    private var repoFilterQuery = ""
    private var repoTypeFilter = "All"
    private var globalExtQuery = ""
    private var statusText = ""

    private val defaultRepo =
        "https://raw.githubusercontent.com/phisher98/cloudstream-extensions-phisher/refs/heads/builds/repo.json"

    private data class PlayableLink(
        val url: String,
        val referer: String?,
        val headers: HashMap<String, String>,
        val name: String,
        val source: String,
        val quality: String,
        val typeHint: String
    )

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun bg(color: Int, radiusDp: Int = 12): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        pm = (application as App).pluginManager
        pm.attachActivity(this)
        pm.onUpdate = { runOnUiThread { render() } }

        searchAdapter = SearchAdapter()
        searchAdapter.onClick = { item -> onResultClick(item) }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        contentContainer = FrameLayout(this)
        root.addView(contentContainer, LinearLayout.LayoutParams(-1, 0, 1f))

        bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0A0A0A"))
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }
        root.addView(bottomNav, LinearLayout.LayoutParams(-1, dp(62)))

        setContentView(root)

        lifecycleScope.launch {
            if (pm.repos.isEmpty()) {
                statusText = "Loading default repo..."
                render()
                pm.addRepo(defaultRepo)
            }
            pm.refreshAllRepos()
            statusText = "Ready"
            render()
        }
        render()
    }

    private fun render() {
        renderBottomNav()
        contentContainer.removeAllViews()
        when (currentTab) {
            "ext" -> renderExtensionsTab()
            "home" -> renderHomeTab()
            "search" -> renderSearchTab()
            "lib" -> renderSimpleTab("Library", "Saved movies will appear here.")
            "down" -> renderDownloadsTab()
        }
    }

    private fun renderBottomNav() {
        bottomNav.removeAllViews()
        val tabs = listOf("home" to "🏠", "search" to "🔍", "lib" to "📁", "down" to "⬇", "ext" to "⚙")
        for ((key, icon) in tabs) {
            val tv = TextView(this).apply {
                text = icon
                textSize = 24f
                gravity = Gravity.CENTER
                setTextColor(if (currentTab == key) Color.parseColor("#4B5CFF") else Color.parseColor("#888888"))
                setOnClickListener {
                    openedRepoUrl = null
                    currentTab = key
                    render()
                }
            }
            bottomNav.addView(tv, LinearLayout.LayoutParams(0, -1, 1f))
        }
    }

    private fun renderExtensionsTab() {
        val repoUrl = openedRepoUrl
        if (repoUrl != null) renderRepoDetail(repoUrl) else renderRepoList()
    }

    private fun renderRepoList() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(8))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "←"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, dp(12), 0)
        })
        header.addView(TextView(this).apply {
            text = "Extensions"
            textSize = 24f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(header)

        val searchBox = EditText(this).apply {
            hint = "Search..."
            setHintTextColor(Color.parseColor("#888888"))
            setTextColor(Color.WHITE)
            setSingleLine(true)
            background = bg(Color.parseColor("#1A1A1A"), 24)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setText(globalExtQuery)
            addTextChangedListener(simpleWatcher { s -> globalExtQuery = s; render() })
        }
        container.addView(searchBox, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(12); bottomMargin = dp(8)
        })

        val scroll = ScrollView(this)
        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val filteredRepos = pm.repos.filter {
            globalExtQuery.isBlank() || it.name.contains(globalExtQuery, true) || it.description.contains(globalExtQuery, true)
        }
        for (repo in filteredRepos) listLayout.addView(buildRepoRow(repo))

        listLayout.addView(Button(this).apply {
            text = "+ Add repository"
            setTextColor(Color.WHITE)
            background = bg(Color.parseColor("#1E1E1E"), 16)
            setOnClickListener { showAddRepoDialog() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        scroll.addView(listLayout)
        container.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val downloaded = pm.totalDownloadedCount()
        val total = pm.totalPluginsCount().coerceAtLeast(downloaded)
        val notDownloaded = (total - downloaded).coerceAtLeast(0)

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = total.coerceAtLeast(1)
            progress = downloaded
        }
        container.addView(progress, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(8) })

        val summaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        summaryRow.addView(TextView(this).apply {
            text = "● Downloaded: $downloaded"
            setTextColor(Color.WHITE)
            textSize = 12f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        summaryRow.addView(TextView(this).apply {
            text = "● Disabled: 0"
            setTextColor(Color.WHITE)
            textSize = 12f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        summaryRow.addView(TextView(this).apply {
            text = "● Not downloaded: $notDownloaded"
            setTextColor(Color.parseColor("#AAAAAA"))
            textSize = 12f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(summaryRow)

        if (statusText.isNotBlank()) {
            container.addView(TextView(this).apply {
                text = statusText
                setTextColor(Color.parseColor("#7CFC00"))
                textSize = 11f
                setPadding(0, dp(4), 0, 0)
            })
        }
        contentContainer.addView(container, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildRepoRow(repo: RepoInfo): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(12), dp(8), dp(12))
            setOnClickListener {
                openedRepoUrl = repo.url
                repoFilterQuery = ""
                repoTypeFilter = "All"
                render()
                lifecycleScope.launch { pm.refreshAllRepos(); render() }
            }
        }
        val icon = ImageView(this)
        ImageUtils.load(repo.iconUrl, repo.name, icon)
        row.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)).apply { rightMargin = dp(14) })

        val textCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val downloaded = pm.downloadedCountForRepo(repo.url)
        val total = repo.totalPlugins.coerceAtLeast(downloaded)
        textCol.addView(TextView(this).apply {
            text = repo.name
            setTextColor(Color.WHITE)
            textSize = 17f
        })
        textCol.addView(TextView(this).apply {
            text = "Downloaded: $downloaded/$total"
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(0, dp(2), 0, dp(2))
        })
        if (repo.description.isNotBlank()) {
            textCol.addView(TextView(this).apply {
                text = repo.description
                setTextColor(Color.parseColor("#999999"))
                textSize = 12f
            })
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, -2, 1f))

        row.addView(TextView(this).apply {
            text = "🗑"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            setOnClickListener { pm.deleteRepo(repo.url); render() }
        })
        return row
    }

    private fun renderRepoDetail(repoUrl: String) {
        val repo = pm.repos.firstOrNull { it.url == repoUrl }
        val allPlugins = pm.pluginsByRepo[repoUrl] ?: emptyList()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(16), dp(12), dp(8))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "←"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(0, 0, dp(12), 0)
            setOnClickListener { openedRepoUrl = null; render() }
        })
        header.addView(TextView(this).apply {
            text = repo?.name ?: "Repository"
            textSize = 20f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        container.addView(header)

        val searchBox = EditText(this).apply {
            hint = "Search..."
            setHintTextColor(Color.parseColor("#888888"))
            setTextColor(Color.WHITE)
            setSingleLine(true)
            background = bg(Color.parseColor("#1A1A1A"), 24)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setText(repoFilterQuery)
            addTextChangedListener(simpleWatcher { s -> repoFilterQuery = s; render() })
        }
        container.addView(searchBox, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(12); bottomMargin = dp(8)
        })

        val chipsScroll = HorizontalScrollView(this)
        val chipsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (chip in listOf("Movie", "Series", "Anime", "Cartoon", "All")) {
            chipsRow.addView(TextView(this).apply {
                text = chip
                setTextColor(if (repoTypeFilter == chip) Color.BLACK else Color.WHITE)
                background = bg(if (repoTypeFilter == chip) Color.WHITE else Color.parseColor("#222222"), 18)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                textSize = 14f
                setOnClickListener { repoTypeFilter = chip; render() }
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        chipsScroll.addView(chipsRow)
        container.addView(chipsScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val filtered = allPlugins.filter { p ->
            val qOk = repoFilterQuery.isBlank() || p.name.contains(repoFilterQuery, true) || p.description.contains(repoFilterQuery, true)
            val typeOk = repoTypeFilter == "All" ||
                p.tvTypes.any { it.contains(repoTypeFilter, true) } ||
                (repoTypeFilter == "Series" && p.tvTypes.any { it.contains("Tv", true) })
            qOk && typeOk
        }

        val scroll = ScrollView(this)
        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (filtered.isEmpty()) {
            listLayout.addView(TextView(this).apply {
                text = "কোনো প্লাগিন নেই (অথবা লোড হচ্ছে...)"
                setTextColor(Color.GRAY)
                setPadding(dp(8), dp(24), dp(8), dp(8))
            })
        }
        for (p in filtered) listLayout.addView(buildPluginRow(p))
        scroll.addView(listLayout)
        container.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val downloaded = allPlugins.count { pm.isDownloaded(it) }
        val notDownloaded = allPlugins.size - downloaded
        container.addView(TextView(this).apply {
            text = "Downloaded: $downloaded   Disabled: 0   Not downloaded: $notDownloaded"
            setTextColor(Color.parseColor("#AAAAAA"))
            textSize = 12f
            setPadding(dp(4), dp(8), dp(4), dp(4))
        })
        contentContainer.addView(container, FrameLayout.LayoutParams(-1, -1))
    }

    private fun buildPluginRow(p: PluginInfo): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(12), dp(4), dp(12))
        }
        val icon = ImageView(this)
        ImageUtils.load(p.iconUrl, p.name, icon)
        row.addView(icon, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = p.name
            setTextColor(Color.WHITE)
            textSize = 16f
        })
        val flag = languageFlag(p.language)
        val ver = if (p.version > 0) "v${p.version}" else ""
        val size = if (p.sizeKb > 0) "${p.sizeKb} kB" else ""
        col.addView(TextView(this).apply {
            text = listOf(flag, ver, size).filter { it.isNotBlank() }.joinToString("  ")
            setTextColor(Color.parseColor("#CCCCCC"))
            textSize = 12f
        })
        if (p.description.isNotBlank()) {
            col.addView(TextView(this).apply {
                text = p.description
                setTextColor(Color.parseColor("#888888"))
                textSize
