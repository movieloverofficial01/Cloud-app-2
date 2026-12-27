package com.nexus.stream

import android.app.Activity
import android.content.Context
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.plugins.BasePlugin
import dalvik.system.DexClassLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipFile

data class RepoInfo(
    val url: String,
    var name: String,
    var description: String = "",
    var iconUrl: String? = null,
    val pluginLists: MutableList<String> = mutableListOf(),
    var totalPlugins: Int = 0
)

data class PluginInfo(
    val repoUrl: String,
    val name: String,
    val internalName: String,
    val jarUrl: String,
    val description: String,
    val version: Int,
    val language: String,
    val iconUrl: String?,
    val tvTypes: List<String>,
    var sizeKb: Int = 0
)

class PluginManager(private val ctx: Context) {
    private val http = OkHttpClient()
    private val pluginsDir = File(ctx.filesDir, "plugins").apply { mkdirs() }

    val repos = CopyOnWriteArrayList<RepoInfo>()
    val pluginsByRepo = ConcurrentHashMap<String, MutableList<PluginInfo>>()
    private val mainApis = CopyOnWriteArrayList<MainAPI>()
    private val loadedPlugins = ConcurrentHashMap<String, BasePlugin>()
    private val lastErrors = CopyOnWriteArrayList<String>()

    @Volatile var onUpdate: (() -> Unit)? = null

    init {
        initCloudstreamContext(ctx)
        loadSavedRepos()
        autoLoadDownloadedJars()
    }

    fun attachActivity(activity: Activity) {
        initCloudstreamContext(activity)
    }

    fun allApis(): List<MainAPI> = mainApis.toList()
    fun apiCount(): Int = mainApis.size
    fun apiNames(): List<String> = mainApis.map { it.name }.distinct()
    fun errors(): List<String> = lastErrors.toList()

    fun isDownloaded(p: PluginInfo): Boolean = jarFile(p.name, p.internalName).exists()

    fun downloadedCountForRepo(repoUrl: String): Int {
        val list = pluginsByRepo[repoUrl] ?: return 0
        return list.count { isDownloaded(it) }
    }

    fun totalDownloadedCount(): Int =
        pluginsByRepo.values.sumOf { list -> list.count { isDownloaded(it) } }

    fun totalPluginsCount(): Int =
        repos.sumOf { it.totalPlugins }.coerceAtLeast(pluginsByRepo.values.sumOf { it.size })

    private fun jarFile(name: String, internalName: String): File {
        val safe = (internalName.ifBlank { name }).replace(Regex("[^a-zA-Z0-9]"), "_") + ".jar"
        return File(pluginsDir, safe)
    }

    private fun logErr(msg: String) {
        lastErrors.add(msg)
        if (lastErrors.size > 30) lastErrors.removeAt(0)
    }

    private fun loadSavedRepos() {
        try {
            val raw = App.loadRepos(ctx) ?: return
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val r = RepoInfo(
                    url = o.getString("url"),
                    name = o.optString("name", "Repo"),
                    description = o.optString("description", ""),
                    iconUrl = o.optString("iconUrl").takeIf { it.isNotBlank() },
                    totalPlugins = o.optInt("totalPlugins", 0)
                )
                val pl = o.optJSONArray("pluginLists")
                if (pl != null) {
                    for (j in 0 until pl.length()) r.pluginLists.add(pl.getString(j))
                }
                repos.add(r)
            }
        } catch (_: Throwable) {}
    }

    private fun saveRepos() {
        try {
            val arr = JSONArray()
            for (r in repos) {
                val o = JSONObject()
                o.put("url", r.url)
                o.put("name", r.name)
                o.put("description", r.description)
                o.put("iconUrl", r.iconUrl ?: "")
                o.put("totalPlugins", r.totalPlugins)
                val pl = JSONArray()
                r.pluginLists.forEach { pl.put(it) }
                o.put("pluginLists", pl)
                arr.put(o)
            }
            App.saveRepos(ctx, arr.toString())
        } catch (_: Throwable) {}
    }

    private fun autoLoadDownloadedJars() {
        Thread {
            try {
                initCloudstreamContext(ctx)
                val files = pluginsDir.listFiles { f -> f.extension == "jar" } ?: return@Thread
                for (f in files) {
                    loadJarByScanning(f, f.nameWithoutExtension)
                }
                onUpdate?.invoke()
            } catch (_: Throwable) {}
        }.start()
    }

    suspend fun addRepo(url: String): Boolean = withContext(Dispatchers.IO) {
        val norm = App.normalizeUrl(url)
        if (repos.any { it.url == norm }) return@withContext true
        try {
            val body = httpGet(norm) ?: return@withContext false
            val obj = JSONObject(body)
            val pluginListsArr = obj.optJSONArray("pluginLists")
            val plList = mutableListOf<String>()
            if (pluginListsArr != null) {
                for (i in 0 until pluginListsArr.length()) plList.add(pluginListsArr.getString(i))
            }
            val repo = RepoInfo(
                url = norm,
                name = obj.optString("name", "Repository"),
                description = obj.optString("description", ""),
                iconUrl = obj.optString("iconUrl", "").takeIf { it.isNotBlank() },
                pluginLists = plList
            )
            repos.add(repo)
            refreshRepo(repo)
            saveRepos()
            onUpdate?.invoke()
            true
        } catch (t: Throwable) {
            logErr("Repo add fail: ${t.message}")
            false
        }
    }

    fun deleteRepo(url: String) {
        repos.removeAll { it.url == url }
        pluginsByRepo.remove(url)
        saveRepos()
        onUpdate?.invoke()
    }

    suspend fun refreshAllRepos() = withContext(Dispatchers.IO) {
        initCloudstreamContext(ctx)
        for (r in repos.toList()) refreshRepo(r)
        onUpdate?.invoke()
    }

    private suspend fun refreshRepo(repo: RepoInfo) = withContext(Dispatchers.IO) {
        try {
            val body = httpGet(repo.url)
            if (body != null) {
                val obj = JSONObject(body)
                repo.name = obj.optString("name", repo.name)
                repo.description = obj.optString("description", repo.description)
                val icon = obj.optString("iconUrl", "").ifBlank { obj.optString("icon", "") }
                if (icon.isNotBlank()) repo.iconUrl = icon
            }

            val list = mutableListOf<PluginInfo>()
            for (plUrl in repo.pluginLists) {
                val plBody = httpGet(plUrl) ?: continue
                val arr = JSONArray(plBody)
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    val tvTypes = mutableListOf<String>()
                    val tvArr = p.optJSONArray("tvTypes")
                    if (tvArr != null) for (k in 0 until tvArr.length()) tvTypes.add(tvArr.getString(k))
                    list.add(
                        PluginInfo(
                            repoUrl = repo.url,
                            name = p.optString("name", p.optString("internalName")),
                            internalName = p.optString("internalName"),
                            jarUrl = p.optString("url"),
                            description = p.optString("description", ""),
                            version = p.optInt("version", 0),
                            language = p.optString("language", "en"),
                            iconUrl = p.optString("iconUrl", "").takeIf { it.isNotBlank() },
                            tvTypes = tvTypes
                        )
                    )
                }
            }
            repo.totalPlugins = list.size
            pluginsByRepo[repo.url] = list
            saveRepos()
            onUpdate?.invoke()
        } catch (t: Throwable) {
            logErr("Refresh fail: ${t.message}")
        }
    }

    suspend fun downloadAndLoad(plugin: PluginInfo): Boolean = withContext(Dispatchers.IO) {
        try {
            initCloudstreamContext(ctx)
            val jar = jarFile(plugin.name, plugin.internalName)
            if (jar.exists()) {
                jar.setWritable(true)
                jar.delete()
            }
            val bytes = httpGetBytes(plugin.jarUrl) ?: return@withContext false
            plugin.sizeKb = (bytes.size / 1024).coerceAtLeast(1)
            jar.writeBytes(bytes)
            jar.setReadable(true, false)
            jar.setReadOnly()

            val ok = loadJarByScanning(jar, plugin.internalName)
            onUpdate?.invoke()
            ok
        } catch (t: Throwable) {
            logErr("DL fail ${plugin.name}: ${t.message}")
            false
        }
    }

    fun deletePlugin(plugin: PluginInfo) {
        try {
            val jar = jarFile(plugin.name, plugin.internalName)
            if (jar.exists()) {
                jar.setWritable(true)
                jar.delete()
            }
            val toRemove = mainApis.filter {
                it.name.equals(plugin.name, true) ||
                    it.javaClass.name.contains(plugin.internalName, true) ||
                    it.javaClass.name.contains(plugin.name, true)
            }
            mainApis.removeAll(toRemove)
            loadedPlugins.remove(plugin.internalName)
            onUpdate?.invoke()
        } catch (_: Throwable) {}
    }

    private fun loadJarByScanning(jar: File, internalName: String): Boolean {
        return try {
            initCloudstreamContext(ctx)
            val loader = DexClassLoader(jar.absolutePath, pluginsDir.absolutePath, null, ctx.classLoader)
            val scanned = scanDexClasses(jar)
            val candidates = findClassCandidates(scanned, internalName)

            var loadedAny = false

            for (className in candidates) {
                try {
                    val clazz = loader.loadClass(className)
                    if (BasePlugin::class.java.isAssignableFrom(clazz) && !clazz.isInterface) {
                        val plugin = clazz.getDeclaredConstructor().newInstance() as BasePlugin
                        setPluginContext(plugin, ctx)
                        plugin.load()
                        loadedPlugins[internalName] = plugin
                        collectApisFromHolder()
                        collectApisFromPlugin(plugin)
                        loadedAny = true
                        break
                    }
                } catch (_: Throwable) {}
            }

            for (className in scanned) {
                try {
                    val clazz = loader.loadClass(className)
                    if (MainAPI::class.java.isAssignableFrom(clazz) &&
                        !clazz.isInterface &&
                        !Modifier.isAbstract(clazz.modifiers)
                    ) {
                        val api = clazz.getDeclaredConstructor().newInstance() as MainAPI
                        addApi(api)
                        loadedAny = true
                    }
                } catch (_: Throwable) {}
            }

            collectApisFromHolder()
            loadedAny
        } catch (t: Throwable) {
            logErr("Load fail $internalName: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun findClassCandidates(scanned: List<String>, internalName: String): List<String> {
        val out = LinkedHashSet<String>()
        val clean = internalName.substringBefore(".jar").substringBefore("-")
        out.add(clean)
        out.add("com.lagradost.$clean")
        out.add("com.lagradost.${clean}Plugin")
        out.add("${clean}Plugin")
        out.add("com.phisher98.$clean")

        val needle = clean.lowercase()
        val sorted = scanned
            .filterNot { it.startsWith("com.lagradost.cloudstream3.") && !it.lowercase().contains(needle) }
            .sortedByDescending { cls ->
                val l = cls.lowercase()
                when {
                    l == needle -> 100
                    l.endsWith(".$needle") -> 95
                    l.endsWith("${needle}plugin") -> 90
                    l.contains(needle) -> 85
                    l.endsWith("plugin") || l.endsWith("provider") -> 70
                    !cls.contains('$') -> 20
                    else -> 0
                }
            }
        out.addAll(sorted.take(150))
        return out.toList()
    }

    private fun scanDexClasses(jar: File): List<String> {
        val classes = LinkedHashSet<String>()
        try {
            ZipFile(jar).use { zip ->
                val entries = zip.entries().toList().filter { it.name.endsWith(".dex") }
                for (e in entries) {
                    val bytes = zip.getInputStream(e).readBytes()
                    parseDexClasses(bytes, classes)
                }
            }
        } catch (_: Throwable) {}
        return classes.toList()
    }

    private fun parseDexClasses(dex: ByteArray, out: MutableSet<String>) {
        if (dex.size < 112) return
        val size = readIntLE(dex, 56)
        val off = readIntLE(dex, 60)
        if (size <= 0 || off <= 0 || off + size * 4 > dex.size) return
        for (i in 0 until size) {
            val strOff = readIntLE(dex, off + i * 4)
            if (strOff <= 0 || strOff >= dex.size) continue
            var pos = strOff
            var b = dex[pos].toInt() and 0xFF
            while ((b and 0x80) != 0 && pos + 1 < dex.size) {
                pos++
                b = dex[pos].toInt() and 0xFF
            }
            pos++
            if (pos >= dex.size || (dex[pos].toInt() and 0xFF) != 'L'.code) continue
            val sb = StringBuilder()
            var j = pos
            while (j < dex.size) {
                val c = dex[j].toInt() and 0xFF
                if (c == 0) break
                sb.append(c.toChar())
                j++
            }
            val raw = sb.toString()
            if (raw.length > 2 && raw.endsWith(";")) {
                out.add(raw.substring(1, raw.length - 1).replace('/', '.'))
            }
        }
    }

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun initCloudstreamContext(context: Context) {
        val contextClassNames = listOf(
            "com.lagradost.cloudstream3.CommonActivity",
            "com.lagradost.cloudstream3.CommonActivity\$Companion",
            "com.lagradost.cloudstream3.CloudstreamApp"
        )
        for (name in contextClassNames) {
            try {
                val cls = Class.forName(name)
                val inst = try {
                    cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
                } catch (_: Throwable) {
                    null
                }
                for (f in cls.declaredFields) {
                    try {
                        f.isAccessible = true
                        val target = if (Modifier.isStatic(f.modifiers)) null else inst
                        if (Activity::class.java.isAssignableFrom(f.type) && context is Activity) {
                            f.set(target, context)
                        } else if (Context::class.java.isAssignableFrom(f.type)) {
                            f.set(target, context)
                        }
                    } catch (_: Throwable) {}
                }
                for (m in cls.declaredMethods) {
                    if ((m.name == "setContext" || m.name == "setActivity" || m.name == "init") && m.parameterCount == 1) {
                        try {
                            m.isAccessible = true
                            if (m.parameterTypes[0].isAssignableFrom(context.javaClass)) {
                                m.invoke(inst, context)
                            }
                        } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }

        try {
            val holder = Class.forName("com.lagradost.cloudstream3.APIHolder")
            val inst = try {
                holder.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            } catch (_: Throwable) {
                null
            }
            for (m in holder.declaredMethods) {
                if (m.name.equals("init", true)) {
                    try {
                        m.isAccessible = true
                        if (m.parameterCount == 0) m.invoke(inst)
                        else if (m.parameterCount == 1) m.invoke(inst, context)
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}

        try {
            val appCls = Class.forName("com.lagradost.cloudstream3.app")
            val inst = try {
                appCls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            } catch (_: Throwable) {
                null
            }
            for (m in appCls.declaredMethods) {
                if (m.name.equals("init", true)) {
                    try {
                        m.isAccessible = true
                        when (m.parameterCount) {
                            0 -> m.invoke(inst)
                            1 -> m.invoke(inst, context)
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
                if (f.name.contains("context", true)) {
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
            val inst = try {
                holder.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            } catch (_: Throwable) {
                null
            }
            for (f in holder.declaredFields) {
                if (f.name == "INSTANCE") continue
                try {
                    f.isAccessible = true
                    val target = if (Modifier.isStatic(f.modifiers)) null else inst
                    addApiValues(f.get(target))
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun addApiValues(v: Any?) {
        when (v) {
            null -> return
            is MainAPI -> addApi(v)
            is Map<*, *> -> v.values.forEach { addApiValues(it) }
            is Collection<*> -> v.forEach { addApiValues(it) }
            is Array<*> -> v.forEach { addApiValues(it) }
            else -> try {
                val m = v.javaClass.getMethod("getValue")
                val x = m.invoke(v)
                if (x != null && x !== v) addApiValues(x)
            } catch (_: Throwable) {}
        }
    }

    private fun addApi(api: MainAPI) {
        if (mainApis.none { it.javaClass.name == api.javaClass.name }) {
            mainApis.add(api)
        }
    }

    suspend fun searchAll(query: String) = coroutineScope {
        val apis = mainApis.toList()
        if (apis.isEmpty()) return@coroutineScope emptyList()
        apis.map { api ->
            async(Dispatchers.IO) {
                try {
                    withTimeoutOrNull(15000L) {
                        api.search(query) ?: emptyList()
                    } ?: emptyList()
                } catch (t: Throwable) {
                    logErr("${api.name}: ${t.javaClass.simpleName}: ${t.message}")
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    private fun httpGet(url: String): String? = try {
        val resp = http.newCall(
            Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
        ).execute()
        resp.use { if (!it.isSuccessful) null else it.body?.string() }
    } catch (_: Throwable) {
        null
    }

    private fun httpGetBytes(url: String): ByteArray? = try {
        val resp = http.newCall(
            Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
        ).execute()
        resp.use { if (!it.isSuccessful) null else it.body?.bytes() }
    } catch (_: Throwable) {
        null
    }
}
