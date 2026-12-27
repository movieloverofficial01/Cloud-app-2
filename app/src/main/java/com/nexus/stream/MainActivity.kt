package com.nexus.stream

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.SearchResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : AppCompatActivity() {
    private lateinit var pm: PluginManager
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var repoInput: EditText
    private lateinit var filterInput: EditText
    private lateinit var searchBox: EditText
    private val adapter = SearchAdapter()
    private var autoLoadDone = false

    private data class PlayableLink(
        val url: String,
        val referer: String?,
        val headers: HashMap<String, String>
    )

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        pm = (application as App).pluginManager

        pm.onUpdate = { runOnUiThread { updateStatus() } }
        pm.onLog = { msg -> runOnUiThread { appendLog(msg) } }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101010"))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val title = TextView(this).apply {
            text = "Nexus Stream (CloudStream)"
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(title)

        val repoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        repoInput = EditText(this).apply {
            hint = "CloudStream repo.json URL"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            setSingleLine(true)
            setText(App.getRepoUrl(this@MainActivity))
        }
        val loadBtn = Button(this).apply {
            text = "Load"
            setOnClickListener {
                val url = repoInput.text.toString().trim()
                val filter = filterInput.text.toString().trim()
                if (url.isNotEmpty()) {
                    App.setRepoUrl(this@MainActivity, url)
                    App.setFilter(this@MainActivity, filter)
                    loadRepos(listOf(url), filter)
                }
            }
        }
        repoRow.addView(repoInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        repoRow.addView(loadBtn)
        root.addView(repoRow)

        filterInput = EditText(this).apply {
            hint = "Plugin filter (e.g. TamilMV,VegaMovies)"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            setSingleLine(true)
            setText(App.getFilter(this@MainActivity))
        }
        root.addView(filterInput)

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        searchBox = EditText(this).apply {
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
        searchRow.addView(searchBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(searchBtn)
        root.addView(searchRow)

        status = TextView(this).apply {
            setTextColor(Color.parseColor("#7CFC00"))
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(status)

        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
            setBackgroundColor(Color.parseColor("#181818"))
        }
        root.addView(rv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        logView = TextView(this).apply {
            setTextColor(Color.parseColor("#CCCCCC"))
            textSize = 11f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            maxLines = 8
        }
        root.addView(logView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(130)))

        setContentView(root)

        adapter.onClick = { item -> onResultClick(item) }

        if (pm.apiCount() == 0 && !autoLoadDone) {
            autoLoadDone = true
            loadRepos(listOf(App.getRepoUrl(this)), App.getFilter(this))
        }
        updateStatus()
    }

    private fun updateStatus() {
        status.text = "APIs loaded: ${pm.apiCount()} | Plugins: ${pm.pluginCount()}"
    }

    private fun appendLog(msg: String) {
        val all = pm.logs()
        logView.text = all.takeLast(8).joinToString("\n")
        status.text = "APIs: ${pm.apiCount()} | ${msg.take(45)}"
    }

    private fun loadRepos(repos: List<String>, filter: String) {
        lifecycleScope.launch {
            status.text = "Loading repositories..."
            for (repo in repos) {
                pm.loadRepo(repo, filter)
            }
            updateStatus()
        }
    }

    private fun doSearch(q: String) {
        adapter.clear()
        if (pm.apiCount() == 0) {
            status.text = "API নেই! আগে Load চাপুন"
            return
        }
        status.text = "Searching ${pm.apiCount()} APIs for '$q'..."
        lifecycleScope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    pm.searchAll(q)
                }
                adapter.setAll(results)
                status.text = "Found ${results.size} results"
            } catch (t: Throwable) {
                status.text = "Search error: ${t.javaClass.simpleName}: ${t.message}"
                appendLog("Search err: ${t.message}")
            }
        }
    }

    private fun onResultClick(item: SearchResponse) {
        lifecycleScope.launch {
            try {
                status.text = "Loading links: ${item.name}"
                val apis = pm.allApis()
                if (apis.isEmpty()) return@launch
                val preferred = apis.filter { it.name == item.apiName }
                val candidates = (preferred + apis.filterNot { it.name == item.apiName }).distinct()

                var foundLink: PlayableLink? = null
                for (api in candidates) {
                    if (foundLink != null) break
                    foundLink = withTimeoutOrNull(15000L) {
                        var localLink: PlayableLink? = null
                        try {
                            api.loadLinks(item.url, false, {}) { link ->
                                if (localLink == null) {
                                    val extracted = extractLinkData(link)
                                    if (extracted != null) localLink = extracted
                                }
                            }
                        } catch (_: Throwable) {}
                        localLink
                    }
                }

                val link = foundLink
                if (link != null) {
                    startActivity(Intent(this@MainActivity, PlayerActivity::class.java).apply {
                        putExtra("url", link.url)
                        putExtra("referer", link.referer)
                        putExtra("headers", link.headers)
                        putExtra("title", item.name)
                    })
                } else {
                    status.text = "No playable links found"
                }
            } catch (t: Throwable) {
                status.text = "Link error: ${t.message}"
            }
        }
    }

    private fun extractLinkData(link: Any): PlayableLink? {
        var url: String? = null
        var referer: String? = null
        val headers = HashMap<String, String>()

        try {
            url = link.javaClass.getMethod("getUrl").invoke(link) as? String
        } catch (_: Throwable) {
            try {
                url = link.javaClass.getDeclaredField("url").apply { isAccessible = true }.get(link) as? String
            } catch (_: Throwable) {}
        }
        if (url.isNullOrBlank()) return null

        try {
            referer = link.javaClass.getMethod("getReferer").invoke(link) as? String
        } catch (_: Throwable) {}

        try {
            val h = link.javaClass.getMethod("getHeaders").invoke(link)
            if (h is Map<*, *>) {
                for ((k, v) in h) if (k != null && v != null) headers[k.toString()] = v.toString()
            }
        } catch (_: Throwable) {}

        return PlayableLink(url, referer, headers)
    }
}
