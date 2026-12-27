package com.nexus.stream

import android.app.Application
import android.content.Context
import java.io.File

class App : Application() {
    lateinit var pluginManager: PluginManager
        private set

    override fun onCreate() {
        super.onCreate()
        File(filesDir, "plugins").mkdirs()
        pluginManager = PluginManager(this)
    }

    companion object {
        const val PREFS = "nexus_prefs"
        const val KEY_REPOS = "repos_json"

        fun normalizeUrl(u: String): String {
            var url = u.trim().replace(Regex("\\s+"), "")
            url = url.replace(
                Regex("^https://github\\.com/([^/]+/[^/]+)/blob/"),
                "https://raw.githubusercontent.com/$1/"
            )
            return url
        }

        fun saveRepos(ctx: Context, json: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_REPOS, json).apply()
        }

        fun loadRepos(ctx: Context): String? {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_REPOS, null)
        }
    }
}
