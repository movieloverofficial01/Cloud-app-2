package com.nexus.stream

import android.app.Application
import android.content.Context
import android.os.Looper
import java.io.File

class App : Application() {
    lateinit var pluginManager: PluginManager
        private set

    override fun onCreate() {
        super.onCreate()

        // Background thread crash হলে অ্যাপ বন্ধ না করে লগ দেখাবে
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val msg = "CRASH[${thread.name}]: ${throwable.javaClass.simpleName}: ${throwable.message}"
            PluginManager.recordGlobalCrash(msg)
            if (thread == Looper.getMainLooper().thread) {
                // main thread crash swallow (UI freeze হতে পারে, তবে process মরবে না)
            }
        }

        File(filesDir, "plugins").mkdirs()
        pluginManager = PluginManager(this)
    }

    companion object {
        const val PREFS = "nexus_prefs"
        const val KEY_REPO = "repo_url"
        const val KEY_FILTER = "plugin_filter"

        val DEFAULT_REPOS = listOf(
            "https://raw.githubusercontent.com/recloudstream/cloudstream-extensions/builds/repo.json"
        )

        // ডিফল্ট ফিল্টার: ১০৩টার বদলে শুধু দরকারি ৫টা প্লাগিন লোড হবে
        const val DEFAULT_FILTER = "TamilMV,VegaMovies,AllMovieLand,Anichi,Anikage"

        fun getRepoUrl(ctx: Context): String {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return sp.getString(KEY_REPO, DEFAULT_REPOS.first()) ?: DEFAULT_REPOS.first()
        }

        fun setRepoUrl(ctx: Context, url: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_REPO, url).apply()
        }

        fun getFilter(ctx: Context): String {
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return sp.getString(KEY_FILTER, DEFAULT_FILTER) ?: DEFAULT_FILTER
        }

        fun setFilter(ctx: Context, filter: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_FILTER, filter).apply()
        }
    }
}
