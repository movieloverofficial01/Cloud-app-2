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
    fun pluginCount() = plugins.size
    fun allApis(): List<MainAPI> = mainApis.toList()
    fun logs(): List<String> = logs.toList()

    private fun log(msg: String) {
        logs.add(msg)
        if (logs.size > 200) logs.removeAt(0)
        onLog?.invoke(msg)
    }

    suspend fun loadRepo(repoUrl: String) = withContext(Dispatchers.IO) {
        log("Repo: $repoUrl")
        try {
            initApiHolder()
            val body = httpGet(repoUrl)
            if (body == null) {
                log("Repo load failed (HTTP error / empty)")
                return@withContext
            }
            val obj = JSONObject(body)
            val lists = obj.optJSONArray("pluginLists")
            if (lists == null) {
                log("No pluginLists found")
                return@withContext
            }
            for (i in 0 until lists.length()) {
                loadPluginList(lists.getString(i))
            }
        } catch (t: Throwable) {
            log("Repo err: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            onUpdate?.invoke()
        }
    }

    private suspend fun loadPluginList(url: String) = withContext(Dispatchers.IO) {
        log("Plugin list...")
        try {
            val body = httpGet(url) ?: run {
                log("Plugin list HTTP failed")
                return@withContext
            }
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
            log("List err: ${t.message}")
        }
    }

    private fun loadPlugin(jarUrl: String, internalName: String, displayName: String) {
        if (plugins.containsKey(displayName)) return
        try {
            val dir = File(ctx.filesDir, "plugins").apply {
                mkdirs()
                setWritable(true)
            }
            val safeName = displayName.replace(Regex("[^a-zA-Z0-9]"), "_") + ".jar"
            val jar = File(dir, safeName)

            // পুরনো writable jar থাকলে মুছে নতুন করে লিখি
            if (jar.exists()) {
                jar.setWritable(true)
                if (jar.length() < 1000) jar.delete()
            }

            if (!jar.exists()) {
                val bytes = httpGetBytes(jarUrl) ?: run {
                    log("DL fail: $displayName")
                    return
                }
                jar.writeBytes(bytes)
            }

            // Android 14+ এর জন্য জরুরি: dex file read-only হতে হবে
            jar.setReadable(true, false)
            jar.setReadOnly()

            val loader = DexClassLoader(jar.absolutePath, dir.absolutePath, null, ctx.classLoader)
            val clazz = loader.loadClass(internalName)
            val plugin = clazz.getDeclaredConstructor().newInstance() as BasePlugin

            setPluginContext(plugin, ctx)
            plugin.load()

            plugins[displayName] = plugin
            collectApisFromHolder()
            collectApisFromPlugin(plugin)
            log("OK: $displayName (APIs: ${mainApis.size})")
        } catch (t: Throwable) {
            log("FAIL $displayName: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun initApiHolder() {
        try {
            val holder = Class.forName("com.lagradost.cloudstream3.APIHolder")
            val instance = try {
                holder.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            } catch (_: Throwable) { null }

            for (m in holder.declaredMethods) {
                if (m.name.equals("init", true)) {
                    try {
                        m.isAccessible = true
                        when (m.parameterCount) {
                            0 -> m.invoke(instance)
                            1 -> m.invoke(instance, ctx)
                        }
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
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
            c = c.superclass
        }
    }

    private fun collectApisFromHolder() {
        try {
            val holder = Class.forName("com.lagradost.cloudstream3.APIHolder")
            val instance = try {
                holder.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            } catch (_: Throwable) { null }

            for (f in holder.declaredFields) {
                if (f.name == "INSTANCE") continue
                try {
                    f.isAccessible = true
                    addApiValues(f.get(instance))
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun addApiValues(value: Any?) {
        when (value) {
            null -> return
            is MainAPI -> addApi(value)
            is Map<*, *> -> value.values.forEach { addApiValues(it) }
            is Collection<*> -> value.forEach { addApiValues(it) }
            is Array<*> -> value.forEach { addApiValues(it) }
            else -> {
                try {
                    val m = value.javaClass.getMethod("getValue")
                    val v = m.invoke(value)
                    if (v != null && v !== value) addApiValues(v)
                } catch (_: Throwable) {}
            }
        }
    }

    private fun addApi(api: MainAPI) {
        if (!mainApis.contains(api)) {
            mainApis.add(api)
            log("API: ${api.name}")
        }
    }

    suspend fun searchAll(query: String) = coroutineScope {
        val apis = mainApis.toList()
        if (apis.isEmpty()) return@coroutineScope emptyList()
        apis.map { api ->
            async(Dispatchers.IO) {
                try {
                    api.search(query) ?: emptyList()
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    private fun httpGet(url: String): String? {
        return try {
            val resp = http.newCall(
                Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
            ).execute()
            resp.use {
                if (!it.isSuccessful) {
                    log("HTTP ${it.code} for $url")
                    return null
                }
                it.body?.string()
            }
        } catch (t: Throwable) {
            log("HTTP err: ${t.message}")
            null
        }
    }

    private fun httpGetBytes(url: String): ByteArray? {
        return try {
            val resp = http.newCall(
                Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
            ).execute()
            resp.use {
                if (!it.isSuccessful) return null
                it.body?.bytes()
            }
        } catch (_: Throwable) {
            null
        }
    }
}
