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
        const val KEY_REPO = "repo_url"

        val DEFAULT_REPOS = listOf(
            "https://raw.githubusercontent.com/recloudstream/cloudstream-extensions/builds/repo.json"
        )

        fun getRepoUrl(ctx: Context): String {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return sp.getString(KEY_REPO, DEFAULT_REPOS.first()) ?: DEFAULT_REPOS.first()
        }

        fun setRepoUrl(ctx: Context, url: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_REPO, url)
                .apply()
        }
    }
}
