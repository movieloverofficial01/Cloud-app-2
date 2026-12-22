package com.nexus.stream

import android.content.Intent
import android.os.Bundle
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var pm: PluginManager
    private lateinit var status: TextView
    private val adapter = SearchAdapter()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        pm = (application as App).pluginManager

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        val searchBox = EditText(this).apply { hint = "Search…" }
        val searchBtn = Button(this).apply {
            text = "Search"
            setOnClickListener {
                val q = searchBox.text.toString().trim()
                if (q.isNotEmpty()) doSearch(q)
            }
        }
        status = TextView(this).apply { text = "Ready. APIs: ${pm.apiCount()}" }
        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
        }
        root.addView(searchBox)
        root.addView(searchBtn)
        root.addView(status)
        root.addView(rv, LinearLayout.LayoutParams(-1, -1))
        setContentView(root)

        adapter.onClick = { item ->
            lifecycleScope.launch {
                val api = pm.allApis().firstOrNull { it.name == item.apiName }
                    ?: pm.allApis().firstOrNull()
                val load = api?.load(item) ?: return@launch
                val first = load.links?.firstOrNull() ?: return@launch
                startActivity(
                    Intent(this@MainActivity, PlayerActivity::class.java)
                        .putExtra("url", first.url)
                )
            }
        }
    }

    private fun doSearch(q: String) {
        status.text = "Searching…"
        adapter.clear()
        lifecycleScope.launch {
            val results = pm.searchAll(q)
            adapter.setAll(results)
            status.text = "Found ${results.size}"
        }
    }
}
