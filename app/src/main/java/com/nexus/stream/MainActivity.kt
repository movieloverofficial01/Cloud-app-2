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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Collections

class MainActivity : AppCompatActivity() {
    private lateinit var pm: PluginManager
    private lateinit var stremio: StremioManager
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
        stremio = StremioManager(this)
        pm.attachActivity(this)
        pm.onUpdate = { runOnUiThread { render() } }

        searchAdapter = SearchAdapter()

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
            text = "Extensions & Addons"
            textSize = 22f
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

        // Stremio Addons section
        listLayout.addView(TextView(this).apply {
            text = "Stremio Addons"
            setTextColor(Color.parseColor("#4B7BFF"))
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(6))
        })

        listLayout.addView(Button(this).apply {
            text = "+ Add Stremio Addon (manifest.json)"
            setTextColor(Color.WHITE)
            background = bg(Color.parseColor("#1E2A4A"), 16)
            setOnClickListener { showAddStremioDialog() }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        if (stremio.addons.isEmpty()) {
            listLayout.addView(TextView(this).apply {
                text = "কোনো Stremio addon নেই। উপরে + চেপে Cinemeta বা Torrentio manifest.json যোগ করুন।"
                setTextColor(Color.GRAY)
                textSize = 12f
                setPadding(dp(4), dp(4), dp(4), dp(12))
            })
        }

        for (addon in stremio.addons) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(10), dp(6), dp(10))
            }
            val icon = ImageView(this)
            ImageUtils.load(addon.logo, addon.name, icon)
            row.addView(icon, LinearLayout.LayoutParams(dp(42), dp(42)).apply { rightMargin = dp(12) })

            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(this).apply {
                text = addon.name
                setTextColor(Color.WHITE)
                textSize = 16f
            })
            col.addView(TextView(this).apply {
                text = addon.description.ifBlank { addon.baseUrl }
                setTextColor(Color.parseColor("#999999"))
                textSize = 11f
                maxLines = 1
            })
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

            row.addView(TextView(this).apply {
                text = "🗑"
                textSize = 20f
                setTextColor(Color.WHITE)
                setPadding(dp(12), dp(6), dp(6), dp(6))
                setOnClickListener {
                    stremio.deleteAddon(addon.manifestUrl)
                    render()
                }
            })
            listLayout.addView(row)
        }

        listLayout.addView(TextView(this).apply {
            text = "CloudStream Repositories"
            setTextColor(Color.parseColor("#7CFC00"))
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(18), 0, dp(6))
        })

        val filteredRepos = pm.repos.filter {
            globalExtQuery.isBlank() || it.name.contains(globalExtQuery, true) || it.description.contains(globalExtQuery, true)
        }
        for (repo in filteredRepos) listLayout.addView(buildRepoRow(repo))

        listLayout.addView(Button(this).apply {
            text = "+ Add CloudStream repository"
            setTextColor(Color.WHITE)
            background = bg(Color.parseColor("#1E1E1E"), 16)
            setOnClickListener { showAddRepoDialog() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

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

    private fun showAddStremioDialog() {
        val input = EditText(this).apply {
            hint = "https://v3-cinemeta.strem.io/manifest.json"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle("Add Stremio Addon")
            .setMessage("যেমন: https://v3-cinemeta.strem.io/manifest.json অথবা https://torrentio.strem.fun/manifest.json")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val u = input.text.toString().trim()
                if (u.isNotEmpty()) {
                    statusText = "Adding Stremio addon..."
                    render()
                    lifecycleScope.launch {
                        val ok = stremio.addAddon(u)
                        statusText = if (ok) "Stremio addon added" else "Failed to add Stremio addon"
                        render()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
                textSize = 12f
            })
        }
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

        val downloaded = pm.isDownloaded(p)
        row.addView(TextView(this).apply {
            text = if (downloaded) "🗑" else "⬇"
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(8), dp(8), dp(8))
            setOnClickListener {
                if (pm.isDownloaded(p)) {
                    pm.deletePlugin(p)
                    render()
                } else {
                    statusText = "Downloading ${p.name}..."
                    render()
                    lifecycleScope.launch {
                        val ok = pm.downloadAndLoad(p)
                        statusText = if (ok) "Installed: ${p.name} (APIs: ${pm.apiCount()})" else "Failed: ${p.name}"
                        render()
                    }
                }
            }
        })
        return row
    }

    private fun languageFlag(lang: String): String = when (lang.lowercase()) {
        "hi", "ta", "te", "ml", "kn" -> "🇮🇳"
        "bn" -> "🇧🇩"
        "en" -> "🇬🇧"
        "ja" -> "🇯🇵"
        "ko" -> "🇰🇷"
        "es" -> "🇪🇸"
        "fr" -> "🇫🇷"
        else -> "🌐"
    }

    private fun showAddRepoDialog() {
        val input = EditText(this).apply {
            hint = "https://raw.githubusercontent.com/.../repo.json"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle("Add repository")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val u = input.text.toString().trim()
                if (u.isNotEmpty()) {
                    statusText = "Adding repo..."
                    render()
                    lifecycleScope.launch {
                        val ok = pm.addRepo(u)
                        statusText = if (ok) "Repo added" else "Failed to add repo"
                        render()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderHomeTab() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        box.addView(TextView(this).apply {
            text = "Nexus Stream"
            setTextColor(Color.WHITE)
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
        })
        box.addView(TextView(this).apply {
            text = "CloudStream APIs: ${pm.apiCount()} | Stremio Addons: ${stremio.addons.size}"
            setTextColor(Color.parseColor("#7CFC00"))
            setPadding(0, dp(12), 0, dp(12))
        })
        box.addView(Button(this).apply {
            text = "Go to Extensions & Addons"
            setOnClickListener { currentTab = "ext"; render() }
        })
        box.addView(Button(this).apply {
            text = "Go to Search"
            setOnClickListener { currentTab = "search"; render() }
        })
        contentContainer.addView(box)
    }

    private fun renderSearchTab() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        val apiStatus = TextView(this).apply {
            val names = pm.apiNames()
            text = "CloudStream APIs: ${names.size} | Stremio Addons: ${stremio.addons.size}"
            setTextColor(Color.parseColor("#7CFC00"))
            textSize = 12f
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        box.addView(apiStatus)

        val searchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val searchBox = EditText(this).apply {
            hint = "Search movie..."
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            setSingleLine(true)
        }
        val searchBtn = Button(this).apply {
            text = "Search"
            setOnClickListener {
                val q = searchBox.text.toString().trim()
                if (q.isNotEmpty()) doSearch(q)
            }
        }
        searchRow.addView(searchBox, LinearLayout.LayoutParams(0, -2, 1f))
        searchRow.addView(searchBtn)
        box.addView(searchRow)

        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = searchAdapter
            setBackgroundColor(Color.parseColor("#141414"))
        }
        box.addView(rv, LinearLayout.LayoutParams(-1, 0, 1f))
        contentContainer.addView(box)
    }

    private fun renderDownloadsTab() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        box.addView(TextView(this).apply {
            text = "Downloads"
            setTextColor(Color.WHITE)
            textSize = 22f
        })
        box.addView(Button(this).apply {
            text = "Open Android Downloads"
            setOnClickListener {
                try {
                    startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS))
                } catch (_: Throwable) {}
            }
        })
        contentContainer.addView(box)
    }

    private fun renderSimpleTab(title: String, desc: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        box.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 22f
        })
        box.addView(TextView(this).apply {
            text = desc
            setTextColor(Color.GRAY)
            setPadding(0, dp(12), 0, 0)
        })
        contentContainer.addView(box)
    }

    private fun doSearch(q: String) {
        searchAdapter.clear()
        val csCount = pm.apiCount()
        val strCount = stremio.addons.size
        if (csCount == 0 && strCount == 0) {
            Toast.makeText(this, "কোনো API বা Stremio addon নেই! আগে Extensions থেকে যোগ করুন", Toast.LENGTH_LONG).show()
            render()
            return
        }
        Toast.makeText(this, "Searching CloudStream ($csCount) + Stremio ($strCount)...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val csResults = withContext(Dispatchers.IO) { pm.searchAll(q) }
            val strResults = withContext(Dispatchers.IO) { stremio.searchMeta(q) }

            val unified = mutableListOf<SearchItem>()

            for (item in csResults) {
                unified.add(
                    SearchItem(
                        title = item.name,
                        subtitle = "CloudStream • ${item.apiName ?: "API"}",
                        badge = "☁️",
                        onClick = { onResultClick(item) }
                    )
                )
            }

            for (meta in strResults) {
                unified.add(
                    SearchItem(
                        title = meta.name,
                        subtitle = "Stremio • ${meta.addonName} • ${meta.type}",
                        badge = "🎬",
                        onClick = { onStremioMetaClick(meta) }
                    )
                )
            }

            searchAdapter.setAll(unified)
            if (unified.isEmpty()) {
                val errs = pm.errors().takeLast(3).joinToString("\n")
                Toast.makeText(
                    this@MainActivity,
                    if (errs.isNotBlank()) "ফলাফল নেই। Error:\n$errs" else "ফলাফল নেই (সাইট/অ্যাডনে '$q' পাওয়া যায়নি)",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun onStremioMetaClick(meta: StremioMeta) {
        lifecycleScope.launch {
            Toast.makeText(this@MainActivity, "Loading Stremio streams...", Toast.LENGTH_SHORT).show()
            val streams = withContext(Dispatchers.IO) { stremio.getStreams(meta.type, meta.id) }
            if (streams.isEmpty()) {
                Toast.makeText(this@MainActivity, "কোনো Stremio stream পাওয়া যায়নি", Toast.LENGTH_LONG).show()
                return@launch
            }

            val labels = streams.map { s ->
                buildString {
                    if (s.addonName.isNotBlank()) append("[${s.addonName}] ")
                    if (s.name.isNotBlank()) append(s.name)
                    if (s.title.isNotBlank()) {
                        if (isNotEmpty()) append(" - ")
                        append(s.title.replace('\n', ' ').take(60))
                    }
                }.ifBlank { "Stream" }
            }.toTypedArray()

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Stremio Streams: ${meta.name}")
                .setItems(labels) { _, which ->
                    val s = streams[which]
                    val targetUrl = s.url ?: s.externalUrl
                    if (targetUrl.isNullOrBlank()) {
                        Toast.makeText(this@MainActivity, "এই স্ট্রিমে সরাসরি লিংক নেই", Toast.LENGTH_SHORT).show()
                        return@setItems
                    }
                    val sourceName = listOfNotNull(
                        meta.name.takeIf { it.isNotBlank() },
                        s.addonName.takeIf { it.isNotBlank() },
                        s.name.takeIf { it.isNotBlank() }
                    ).joinToString(" • ")

                    val hint = when {
                        targetUrl.lowercase().contains(".m3u8") -> "m3u8"
                        targetUrl.lowercase().contains(".mpd") -> "dash"
                        else -> "video"
                    }

                    startActivity(Intent(this@MainActivity, PlayerActivity::class.java).apply {
                        putExtra("url", targetUrl)
                        putExtra("typeHint", hint)
                        putExtra("title", meta.name)
                        putStringArrayListExtra("sourceUrls", arrayListOf(targetUrl))
                        putStringArrayListExtra("sourceNames", arrayListOf(sourceName))
                        putStringArrayListExtra("sourceReferers", arrayListOf(""))
                        putStringArrayListExtra("sourceHints", arrayListOf(hint))
                        putExtra("sourceHeadersList", arrayListOf(HashMap<String, String>()))
                    })
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun getProp(obj: Any, vararg names: String): Any? {
        for (name in names) {
            try {
                val m = obj.javaClass.methods.firstOrNull { it.name.equals(name, true) && it.parameterCount == 0 }
                if (m != null) {
                    m.isAccessible = true
                    return m.invoke(obj)
                }
            } catch (_: Throwable) {}
            try {
                val f = obj.javaClass.declaredFields.firstOrNull { it.name.equals(name, true) }
                if (f != null) {
                    f.isAccessible = true
                    return f.get(obj)
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    private fun extractLinkData(link: Any, apiName: String): PlayableLink? {
        val url = (getProp(link, "url", "getUrl") as? String)?.trim()
        if (url.isNullOrBlank()) return null

        val referer = (getProp(link, "referer", "getReferer") as? String)?.takeIf { it.isNotBlank() }
        val headers = HashMap<String, String>()
        val rawHeaders = getProp(link, "headers", "getHeaders")
        if (rawHeaders is Map<*, *>) {
            for ((k, v) in rawHeaders) {
                if (k != null && v != null) headers[k.toString()] = v.toString()
            }
        }

        val name = (getProp(link, "name", "getName") as? String)?.trim() ?: ""
        val source = (getProp(link, "source", "getSource") as? String)?.trim() ?: apiName
        val quality = (getProp(link, "quality", "getQuality")?.toString())?.trim() ?: ""
        val typeRaw = (getProp(link, "type", "getType")?.toString() ?: "").lowercase()
        val isM3u8 = (getProp(link, "isM3u8", "isM3U8") as? Boolean) == true ||
            typeRaw.contains("m3u8") || url.lowercase().contains(".m3u8")
        val isDash = typeRaw.contains("dash") || url.lowercase().contains(".mpd")
        val typeHint = when {
            isM3u8 -> "m3u8"
            isDash -> "dash"
            else -> "video"
        }

        return PlayableLink(
            url = url,
            referer = referer,
            headers = headers,
            name = name,
            source = source,
            quality = quality,
            typeHint = typeHint
        )
    }

    private fun cleanSourceLabel(l: PlayableLink): String {
        val nm = l.name.trim()
        val src = l.source.trim()
        if (nm.isNotBlank() && (nm.contains("[") || nm.contains("(") || !nm.equals(src, true))) {
            return nm
        }
        return src.ifBlank { "Source" }
    }

    private fun onResultClick(item: SearchResponse) {
        lifecycleScope.launch {
            statusText = "Loading links: ${item.name}..."
            val apis = pm.allApis()
            if (apis.isEmpty()) {
                Toast.makeText(this@MainActivity, "কোনো API লোড নেই", Toast.LENGTH_LONG).show()
                return@launch
            }
            val preferred = apis.filter { it.name == item.apiName }
            val candidates = (preferred + apis.filterNot { it.name == item.apiName }).distinct()

            val foundLinks = Collections.synchronizedList(mutableListOf<PlayableLink>())
            var lastError: String? = null

            for (api in candidates) {
                if (foundLinks.isNotEmpty()) break
                withContext(Dispatchers.IO) {
                    try {
                        val loadResp = withTimeoutOrNull(8000L) { api.load(item.url) }
                        if (loadResp != null) {
                            val videos = getProp(loadResp, "videos", "getVideos") as? List<*>
                            videos?.forEach { v ->
                                if (v != null) {
                                    val p = extractLinkData(v, api.name)
                                    if (p != null && foundLinks.none { it.url == p.url }) foundLinks.add(p)
                                }
                            }
                        }
                    } catch (_: Throwable) {}

                    var callbacksDone = false
                    try {
                        api.loadLinks(item.url, false, {}) { link ->
                            val p = extractLinkData(link, api.name)
                            if (p != null && foundLinks.none { it.url == p.url }) {
                                foundLinks.add(p)
                            }
                        }
                    } catch (t: Throwable) {
                        lastError = "${api.name}: ${t.javaClass.simpleName}: ${t.message}"
                    } finally {
                        callbacksDone = true
                    }

                    val start = System.currentTimeMillis()
                    while (System.currentTimeMillis() - start < 20000L) {
                        if (foundLinks.isNotEmpty() && callbacksDone) {
                            delay(2500)
                            break
                        }
                        if (callbacksDone && System.currentTimeMillis() - start > 7000L) break
                        delay(200)
                    }
                }
            }

            if (foundLinks.isEmpty()) {
                val msg = lastError ?: pm.errors().lastOrNull() ?: "Extractor কোনো লিংক দিতে পারেনি"
                Toast.makeText(this@MainActivity, "No playable link found: $msg", Toast.LENGTH_LONG).show()
                statusText = "No links: $msg"
                render()
                return@launch
            }

            openPlayer(item.name, foundLinks)
        }
    }

    private fun openPlayer(title: String, links: List<PlayableLink>) {
        val first = links[0]

        val urls = ArrayList<String>()
        val names = ArrayList<String>()
        val referers = ArrayList<String>()
        val hints = ArrayList<String>()
        val headersList = ArrayList<HashMap<String, String>>()

        for (l in links) {
            urls.add(l.url)
            names.add(cleanSourceLabel(l))
            referers.add(l.referer ?: "")
            hints.add(l.typeHint)
            headersList.add(l.headers)
        }

        startActivity(Intent(this@MainActivity, PlayerActivity::class.java).apply {
            putExtra("url", first.url)
            putExtra("referer", first.referer)
            putExtra("headers", first.headers)
            putExtra("typeHint", first.typeHint)
            putExtra("title", title)
            putStringArrayListExtra("sourceUrls", urls)
            putStringArrayListExtra("sourceNames", names)
            putStringArrayListExtra("sourceReferers", referers)
            putStringArrayListExtra("sourceHints", hints)
            putExtra("sourceHeadersList", headersList)
        })
    }

    private fun simpleWatcher(onChange: (String) -> Unit) = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) { onChange(s?.toString() ?: "") }
    }
}
