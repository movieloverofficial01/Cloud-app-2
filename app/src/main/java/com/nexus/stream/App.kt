package com.nexus.stream

import android.app.Application
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class App : Application() {
    lateinit var pluginManager: PluginManager
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        runCatching { app.init(this) }
        File(filesDir, "plugins").mkdirs()
        pluginManager = PluginManager(this)

        scope.launch {
            pluginManager.loadRepo(
                "https://raw.githubusercontent.com/recloudstream/cloudstream-extensions/builds/repo.json"
            )
        }
    }
}
