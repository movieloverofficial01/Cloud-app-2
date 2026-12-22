package com.nexus.stream

import android.app.Application
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils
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
        // ① CloudStream-এর OkHttp wrapper init
        // internal API; ভার্সনভেদে মেথড নাম বদলাতে পারে
        app.init(this)

        // ② Plugin dir + download dir
        File(filesDir, "plugins").mkdirs()
        pluginManager = PluginManager(this)

        // ③ Startup-এ ডিফল্ট রিপো লোড
        scope.launch {
            pluginManager.loadRepo(
                "https://raw.githubusercontent.com/recloudstream/cloudstream-extensions/builds/repo.json"
            )
        }
    }
}
