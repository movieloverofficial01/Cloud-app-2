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
import java.util.concurrent.CopyOnWriteArrayList

class PluginManager(private val ctx: Context) {
    private val http = OkHttpClient()
    private val plugins = mutableMapOf<String, BasePlugin>()
    private val mainApis = CopyOnWriteArrayList<MainAPI>()
    private val logs = CopyOnWriteArrayList<String>()

    @Volatile var onUpdate: (() -> Unit)? = null
    @Volatile var onLog: ((String) -> Unit)? = null

    fun apiCount() = mainApis.size
    fun allApis(): List<MainAPI> = mainApis.toList()
    fun logs(): List<String> = logs.toList()

    private fun log(msg: String) {
        logs.add(msg)
        if (logs.size > 200) logs.removeAt(0)
        onLog?.invoke(msg)
    }

    suspend fun loadRepo(repoUrl: String) = withContext(Dispatchers.IO) {
        log("Loading repo: $repoUrl")
        try {
            val body = httpGet(repoUrl)
            if (body == null) {
                log("Repo failed: empty response")
                return@withContext
            }
            val obj = JSONObject(body)
            val lists = obj.optJSONArray("pluginLists")
            if (lists != null) {
                for (i in 0 until lists.length()) {
                    loadPluginList(lists.getString(i))
                }
            } else {
                log("This repo has no pluginLists (not a CloudStream repo)")
            }
        } catch (t: Throwable) {
            log("Repo error: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            onUpdate?.invoke()
        }
    }

    private suspend fun loadPluginList(url: String) = withContext(Dispatchers.IO) {
        log("Loading plugin list: $url")
        try {
            val body = httpGet(url) ?: return@withContext
            val arr = JSONArray(body)
            log("Found ${arr.length()} plugins")
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                val jarUrl = p.optString("url")
                val internalName = p.optString("internalName")
                val displayName = p.optString("name", internalName)
                if (jarUrl.isNotEmpty() && internalName.isNotEmpty()) {
                    loadPlugin(jarUrl, internalName, displayName)
                }
            }
        } catch (t: Throwable) {
            log("Plugin list error: ${t.message}")
        }
    }

    private fun loadPlugin(jarUrl: String, internalName: String, displayName: String) {
        if (plugins.containsKey(displayName)) return
        try {
            val dir = File(ctx.filesDir, "plugins").apply { mkdirs() }
            val jar = File(dir, displayName.replace(Regex("[^a-zA-Z0-9]"), "_") + ".jar")
            if (!jar.exists() || jar.length() < 1000) {
                log("Downloading $displayName...")
                val bytes = httpGetBytes(jarUrl) ?: run {
                    log("Download failed: $displayName")
                    return
                }
                jar.writeBytes(bytes)
            }

            val loader = DexClassLoader(jar.absolutePath, dir.absolutePath, null, ctx.classLoader)
            val clazz = loader.loadClass(internalName)
            val plugin = clazz.getDeclaredConstructor().newInstance() as BasePlugin

            setPluginContext(plugin, ctx)
            plugin.load()

            plugins[displayName] = plugin
            collectApisFromHolder()
            collectApisFromPlugin(plugin)
            log("Loaded $displayName (APIs: ${mainApis.size})")
        } catch (t: Throwable) {
            log("Plugin $displayName failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun setPluginContext(plugin: BasePlugin, context: Context) {
        var c: Class<*>? = plugin.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (f.name.contains("context", ignoreCase = true)) {
                    try {
                        f.isAccessible = true
                        f.set(plugin, context)
                    } catch (_: Throwable) {}
                }
            }
            for (m in c.declaredMethods) {
                if ((m.name == "setContext" || m.name == "init") && m.parameterCount == 1) {
                    try {
                        val pt = m.parameterTypes[0]
                        if (pt.isAssignableFrom(Context::class.java)) {
                            m.isAccessible = true
                            m.invoke(plugin, context)
                        }
                    } catch (_: Throwable) {}
                }
            }
            c = c.superclass
        }
    }

    private fun collectApisFromPlugin(plugin: BasePlugin) {
        var c: Class<*>? = plugin.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                try {
                    f.isAccessible = true
                    addApiValues(f.get(plugin))
                } catch (_: Throwable) {}
            }
            for (m in c.declaredMethods) {
                if (m.parameterCount == 0 && (m.name.startsWith("get") || m.name.contains("api", true))) {
                    try {
                        m.isAccessible = true
                        addApiValues(m.invoke(plugin))
                    } catch (_: Throwable) {}
                }
            }
            c = c.superclass
        }
    }

    private fun collectApisFromHolder() {
        try {
            val holderClass = Class.forName("com.lagradost.cloudstream3.APIHolder")
            val instance = try {
                val f = holderClass.getDeclaredField("INSTANCE")
                f.isAccessible = true
                f.get(null)
            } catch (_: Throwable) {
                null
            }
            for (f in holderClass.declaredFields) {
                if (f.name == "INSTANCE") continue
                try {
                    f.isAccessible = true
                    addApiValues(f.get(instance))
                } catch (_: Throwable) {}
            }
            if (instance != null) {
                for (f in holderClass.declaredFields) {
                    try {
                        f.isAccessible = true
                        addApiValues(f.get(instance))
                    } catch (_: Throwable) {}
                }
                for (m in holderClass.declaredMethods) {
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
            is MainAPI -> addApi(value)
            is Map<*, *> -> value.values.forEach { addApiValues(it) }
            is Collection<*> -> value.forEach { addApiValues(it) }
            is Array<*> -> value.forEach { addApiValues(it) }
        }
    }

    private fun addApi(api: MainAPI) {
        if (!mainApis.contains(api)) {
            mainApis.add(api)
            log("API registered: ${api.name}")
        }
    }

    suspend fun searchAll(query: String) = coroutineScope {
        val apis = mainApis.toList()
        if (apis.isEmpty()) {
            log("No APIs loaded for search")
            return@coroutineScope emptyList()
        }
        apis.map { api ->
            async(Dispatchers.IO) {
                try {
                    api.search(query) ?: emptyList()
                } catch (t: Throwable) {
                    log("Search failed ${api.name}: ${t.message}")
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    private fun httpGet(url: String): String? =
        http.newCall(
            Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
        ).execute().use { it.body?.string() }

    private fun httpGetBytes(url: String): ByteArray? =
        http.newCall(
            Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
        ).execute().use { it.body?.bytes() }
}
