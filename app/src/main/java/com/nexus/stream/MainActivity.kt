package com.nexus.stream

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.SearchResponse
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : AppCompatActivity() {
    private lateinit var pm: PluginManager
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var repoInput: EditText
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
            setText(App.DEFAULT_REPOS.first())
        }
        val loadBtn = Button(this).apply {
            text = "Load"
            setOnClickListener {
                val url = repoInput.text.toString().trim()
                if (url.isNotEmpty()) loadRepos(listOf(url))
            }
        }
        repoRow.addView(repoInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        repoRow.addView(loadBtn)
        root.addView(repoRow)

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
            textSize = 14f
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
            setTextColor(Color.parseColor("#BBBBBB"))
            textSize = 11f
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            setMovementMethod(ScrollingMovementMethod())
        }
        root.addView(logView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(130)))

        setContentView(root)

        adapter.onClick = { item -> onResultClick(item) }

        if (pm.apiCount() == 0 && !autoLoadDone) {
            autoLoadDone = true
            loadRepos(App.DEFAULT_REPOS)
        }
        updateStatus()
    }

    private fun updateStatus() {
        status.text = "APIs loaded: ${pm.apiCount()}"
    }

    private fun appendLog(msg: String) {
        val all = pm.logs()
        logView.text = all.takeLast(60).joinToString("\n")
        logView.scrollTo(0, logView.layout?.height ?: 0)
    }

    private fun loadRepos(repos: List<String>) {
        lifecycleScope.launch {
            status.text = "Loading repositories..."
            for (repo in repos) {
                pm.loadRepo(repo)
            }
            updateStatus()
        }
    }

    private fun doSearch(q: String) {
        adapter.clear()
        status.text = "Searching ${pm.apiCount()} APIs for '$q'..."
        lifecycleScope.launch {
            val results = runCatching { pm.searchAll(q) }.getOrDefault(emptyList())
            adapter.setAll(results)
            status.text = "Found ${results.size} results (APIs: ${pm.apiCount()})"
        }
    }

    private fun onResultClick(item: SearchResponse) {
        lifecycleScope.launch {
            status.text = "Loading links: ${item.name}"
            val apis = pm.allApis()
            if (apis.isEmpty()) {
                status.text = "No APIs loaded"
                return@launch
            }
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
                status.text = "No playable links found for ${item.name}"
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
        } catch (_: Throwable) {
            try {
                referer = link.javaClass.getDeclaredField("referer").apply { isAccessible = true }.get(link) as? String
            } catch (_: Throwable) {}
        }

        try {
            val h = link.javaClass.getMethod("getHeaders").invoke(link)
            if (h is Map<*, *>) {
                for ((k, v) in h) if (k != null && v != null) headers[k.toString()] = v.toString()
            }
        } catch (_: Throwable) {
            try {
                val f = link.javaClass.getDeclaredField("headers").apply { isAccessible = true }
                val h = f.get(link)
                if (h is Map<*, *>) {
                    for ((k, v) in h) if (k != null && v != null) headers[k.toString()] = v.toString()
                }
            } catch (_: Throwable) {}
        }

        return PlayableLink(url, referer, headers)
    }
}
