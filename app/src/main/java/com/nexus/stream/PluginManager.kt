package com.nexus.stream

import android.content.Context
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.Plugin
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
    private val loadedPlugins = mutableMapOf<String, Plugin>()
    private val mainApis = mutableListOf<MainAPI>()

    fun apiCount() = mainApis.size
    fun allApis(): List<MainAPI> = mainApis

    /** CloudStream repo.json -> pluginLists -> plugin json -> jar -> Plugin instance */
    suspend fun loadRepo(repoUrl: String) = withContext(Dispatchers.IO) {
        runCatching {
            val repoJson = http.get(repoUrl) ?: return@withContext
            val obj = JSONObject(repoJson)
            val lists = obj.optJSONArray("pluginLists") ?: return@withContext
            for (i in 0 until lists.length()) {
                loadPluginList(lists.getString(i))
            }
        }
    }

    private suspend fun loadPluginList(url: String) = withContext(Dispatchers.IO) {
        runCatching {
            val body = http.get(url) ?: return@withContext
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                val jarUrl = p.getString("url")
                val internalName = p.getString("internalName")
                val displayName = p.optString("name", internalName)
                loadPlugin(jarUrl, internalName, displayName)
            }
        }
    }

    private fun loadPlugin(jarUrl: String, internalName: String, displayName: String) {
        runCatching {
            if (loadedPlugins.containsKey(displayName)) return
            val dir = File(ctx.filesDir, "plugins").apply { mkdirs() }
            val jar = File(dir, "$displayName.jar")
            if (!jar.exists()) {
                val bytes = http.getBytes(jarUrl) ?: return
                jar.writeBytes(bytes)
            }
            val loader = DexClassLoader(
                jar.absolutePath,
                dir.absolutePath,
                null,
                ctx.classLoader
            )
            val clazz = loader.loadClass(internalName)
            val plugin = clazz.getDeclaredConstructor().newInstance() as Plugin

            // ① Plugin.load(context) — এটাই MainAPI register করে
            plugin.load(ctx)

            // ② Plugin.mainApis — register হওয়া API গুলো পাওয়া
            loadedPlugins[displayName] = plugin
            plugin.mainApis?.let { mainApis.addAll(it) }
        }
    }

    suspend fun searchAll(query: String) = coroutineScope {
        mainApis.map { api ->
            async(Dispatchers.IO) {
                runCatching { api.search(query) ?: emptyList() }
                    .getOrDefault(emptyList())
            }
        }.awaitAll().flatten()
    }

    private fun OkHttpClient.get(url: String): String? =
        newCall(Request.Builder().url(url).build()).execute().body?.string()

    private fun OkHttpClient.getBytes(url: String): ByteArray? =
        newCall(Request.Builder().url(url).build()).execute().body?.bytes()
}
