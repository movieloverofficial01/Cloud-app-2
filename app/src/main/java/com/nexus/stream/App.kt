package com.nexus.stream

import android.app.Application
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
        val DEFAULT_REPOS = listOf(
            "https://raw.githubusercontent.com/recloudstream/cloudstream-extensions/builds/repo.json",
            "https://raw.githubusercontent.com/recloudstream/extensions/builds/repo.json"
        )
    }
}
