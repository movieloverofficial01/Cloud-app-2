package com.nexus.stream

import android.content.Context
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.BasePlugin
import dalvik.system.DexClassLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class PluginManager(private val ctx: Context) {
    private val http = OkHttpClient()
    private val plugins = mutableMapOf<String, BasePlugin>()
    private val mainApis = mutableListOf<MainAPI>()

    fun apiCount() = mainApis.size
    fun allApis(): List<MainAPI> = mainApis

    suspend fun loadRepo(repoUrl: String) = withContext(Dispatchers.IO) {
        try {
            val body = httpGet(repoUrl) ?: return@withContext
            val obj = JSONObject(body)
            val lists = obj.optJSONArray("pluginLists") ?: return@withContext
            for (i in 0 until lists.length()) {
                loadPluginList(lists.getString(i))
            }
        } catch (_: Throwable) {
        }
    }

    private suspend fun loadPluginList(url: String) = withContext(Dispatchers.IO) {
        try {
            val body = httpGet(url) ?: return@withContext
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                loadPlugin(
                    jarUrl = p.getString("url"),
                    internalName = p.getString("internalName"),
                    displayName = p.optString("name", p.getString("internalName"))
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun loadPlugin(jarUrl: String, internalName: String, displayName: String) {
        try {
            if (plugins.containsKey(displayName)) return
            val dir = File(ctx.filesDir, "plugins").apply { mkdirs() }
            val jar = File(dir, displayName.replace(Regex("[^a-zA-Z0-9]"), "_") + ".jar")
            if (!jar.exists()) {
                val bytes = httpGetBytes(jarUrl) ?: return
                jar.writeBytes(bytes)
            }
            val loader = DexClassLoader(jar.absolutePath, dir.absolutePath, null, ctx.classLoader)
            val clazz = loader.loadClass(internalName)
            val plugin = clazz.getDeclaredConstructor().newInstance() as BasePlugin

            // context সেট করা (রিফ্লেকশন)
            try {
                val f = BasePlugin::class.java.getDeclaredField("context")
                f.isAccessible = true
                f.set(plugin, ctx)
            } catch (_: Throwable) {
            }

            // load() প্যারামিটার ছাড়া
            plugin.load()

            plugins[displayName] = plugin
            extractApis(plugin)
            extractFromApiHolder()
        } catch (_: Throwable) {
        }
    }

    private fun extractApis(plugin: BasePlugin) {
        try {
            var c: Class<*>? = plugin.javaClass
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    try {
                        f.isAccessible = true
                        addApiValues(f.get(plugin))
                    } catch (_: Throwable) {}
                }
                for (m in c.declaredMethods) {
                    if (m.parameterCount == 0 && m.name.startsWith("get")) {
                        try {
                            m.isAccessible = true
                            addApiValues(m.invoke(plugin))
                        } catch (_: Throwable) {}
                    }
                }
                c = c.superclass
            }
        } catch (_: Throwable) {
        }
    }

    private fun extractFromApiHolder() {
        try {
            val holder = Class.forName("com.lagradost.cloudstream3.APIHolder")
            for (f in holder.declaredFields) {
                try {
                    f.isAccessible = true
                    addApiValues(f.get(null))
                } catch (_: Throwable) {}
            }
            val instance = try {
                holder.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            } catch (_: Throwable) {
                null
            }
            if (instance != null) {
                for (m in holder.declaredMethods) {
                    if (m.parameterCount == 0) {
                        try {
                            m.isAccessible = true
                            addApiValues(m.invoke(instance))
                        } catch (_: Throwable) {}
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun addApiValues(value: Any?) {
        when (value) {
            is MainAPI -> if (!mainApis.contains(value)) mainApis.add(value)
            is Collection<*> -> value.forEach { item ->
                if (item is MainAPI && !mainApis.contains(item)) mainApis.add(item)
            }
            is Array<*> -> value.forEach { item ->
                if (item is MainAPI && !mainApis.contains(item)) mainApis.add(item)
            }
        }
    }

    suspend fun searchAll(query: String) = coroutineScope {
        mainApis.map { api ->
            async(Dispatchers.IO) {
                try {
                    api.search(query) ?: emptyList()
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    private fun httpGet(url: String): String? =
        http.newCall(Request.Builder().url(url).build()).execute().body?.string()

    private fun httpGetBytes(url: String): ByteArray? =
        http.newCall(Request.Builder().url(url).build()).execute().body?.bytes()
}
