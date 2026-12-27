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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipFile

class PluginManager(private val ctx: Context) {
    private val http = OkHttpClient()
    private val plugins = mutableMapOf<String, BasePlugin>()
    private val loadedNames = mutableSetOf<String>()
    private val mainApis = CopyOnWriteArrayList<MainAPI>()
    private val logs = CopyOnWriteArrayList<String>()

    private val resolvedFile = File(ctx.filesDir, "resolved_classes.json")
    private val resolvedClasses = mutableMapOf<String, String>()

    @Volatile var onUpdate: (() -> Unit)? = null
    @Volatile var onLog: ((String) -> Unit)? = null

    init {
        currentInstance = this
        loadResolved()
    }

    companion object {
        @Volatile
        private var currentInstance: PluginManager? = null
        private val globalCrashes = CopyOnWriteArrayList<String>()

        fun recordGlobalCrash(msg: String) {
            globalCrashes.add(msg)
            if (globalCrashes.size > 50) globalCrashes.removeAt(0)
            currentInstance?.log(msg)
        }
    }

    fun apiCount() = mainApis.size
    fun pluginCount() = loadedNames.size
    fun allApis(): List<MainAPI> = mainApis.toList()
    fun logs(): List<String> = logs.toList()

    private fun log(msg: String) {
        logs.add(msg)
        if (logs.size > 200) logs.removeAt(0)
        onLog?.invoke(msg)
    }

    private fun loadResolved() {
        try {
            if (resolvedFile.exists()) {
                val obj = JSONObject(resolvedFile.readText())
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    resolvedClasses[k] = obj.optString(k)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun saveResolved(displayName: String, className: String) {
        resolvedClasses[displayName] = className
        try {
            val obj = JSONObject()
            for ((k, v) in resolvedClasses) obj.put(k, v)
            resolvedFile.writeText(obj.toString())
        } catch (_: Throwable) {}
    }

    suspend fun loadRepo(repoUrl: String, filter: String = "") = withContext(Dispatchers.IO) {
        log("Repo: $repoUrl")
        try {
            initCloudstreamContext()
            val body = httpGet(repoUrl)
            if (body == null) {
                log("Repo load failed")
                return@withContext
            }
            val obj = JSONObject(body)
            val lists = obj.optJSONArray("pluginLists")
            if (lists == null) {
                log("No pluginLists")
                return@withContext
            }
            for (i in 0 until lists.length()) {
                loadPluginList(lists.getString(i), filter)
            }
        } catch (t: Throwable) {
            log("Repo err: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            onUpdate?.invoke()
        }
    }

    private suspend fun loadPluginList(url: String, filter: String) = withContext(Dispatchers.IO) {
        log("Plugin list...")
        try {
            val body = httpGet(url) ?: return@withContext
            val arr = JSONArray(body)
            log("Found ${arr.length()} plugins")

            val tokens = filter.split(',', ' ', ';')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }

            val selected = mutableListOf<JSONObject>()
            if (tokens.isEmpty()) {
                for (i in 0 until minOf(arr.length(), 8)) {
                    selected.add(arr.getJSONObject(i))
                }
            } else {
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    val name = p.optString("name", "").lowercase()
                    val internal = p.optString("internalName", "").lowercase()
                    if (tokens.any { name.contains(it) || internal.contains(it) }) {
                        selected.add(p)
                        if (selected.size >= 15) break
                    }
                }
                if (selected.isEmpty()) {
                    for (i in 0 until minOf(arr.length(), 5)) {
                        selected.add(arr.getJSONObject(i))
                    }
                }
            }

            log("Loading ${selected.size} / ${arr.length()} plugins")
            for (p in selected) {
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
        if (loadedNames.contains(displayName)) return
        try {
            val dir = File(ctx.filesDir, "plugins").apply {
                mkdirs()
                setWritable(true)
            }
            val safeName = displayName.replace(Regex("[^a-zA-Z0-9]"), "_") + ".jar"
            val jar = File(dir, safeName)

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

            jar.setReadable(true, false)
            jar.setReadOnly()

            val loader = DexClassLoader(jar.absolutePath, dir.absolutePath, null, ctx.classLoader)

            val candidates = mutableListOf<String>()
            val cached = resolvedClasses[displayName]
            if (!cached.isNullOrBlank()) candidates.add(cached)
            candidates.addAll(findClassCandidates(jar, internalName))

            for (className in candidates.distinct()) {
                try {
                    val clazz = loader.loadClass(className)

                    if (BasePlugin::class.java.isAssignableFrom(clazz)) {
                        val plugin = clazz.getDeclaredConstructor().newInstance() as BasePlugin
                        setPluginContext(plugin, ctx)
                        plugin.load()
                        plugins[displayName] = plugin
                        loadedNames.add(displayName)
                        saveResolved(displayName, className)
                        collectApisFromHolder()
                        collectApisFromPlugin(plugin)
                        log("OK: $displayName -> ${clazz.name} (APIs: ${mainApis.size})")
                        return
                    }

                    if (MainAPI::class.java.isAssignableFrom(clazz)) {
                        val api = clazz.getDeclaredConstructor().newInstance() as MainAPI
                        addApi(api)
                        loadedNames.add(displayName)
                        saveResolved(displayName, className)
                        log("OK(MainAPI): $displayName -> ${clazz.name}")
                        return
                    }
                } catch (_: Throwable) {
                }
            }

            log("FAIL $displayName: no matching class")
        } catch (t: Throwable) {
            log("FAIL $displayName: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun initCloudstreamContext() {
        val classes = listOf(
            "com.lagradost.cloudstream3.CommonActivity",
            "com.lagradost.cloudstream3.APIHolder",
            "com.lagradost.cloudstream3.CloudstreamApp"
        )
        for (name in classes) {
            try {
                val cls = Class.forName(name)
                val instance = try {
                    cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
                } catch (_: Throwable) {
                    null
                }
                for (f in cls.declaredFields) {
                    try {
                        f.isAccessible = true
                        val isStatic = Modifier.isStatic(f.modifiers)
                        val target = if (isStatic) null else instance
                        if (Context::class.java.isAssignableFrom(f.type)) {
                            f.set(target, ctx)
                        } else if (android.app.Activity::class.java.isAssignableFrom(f.type) && ctx is android.app.Activity) {
                            f.set(target, ctx)
                        }
                    } catch (_: Throwable) {}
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
                        when (m.parameterCount) {
                            0 -> m.invoke(inst)
                            1 -> m.invoke(inst, ctx)
                        }
                    } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    private fun findClassCandidates(jar: File, internalName: String): List<String> {
        val result = LinkedHashSet<String>()
        result.add(internalName)
        result.add("com.lagradost.$internalName")
        result.add("com.lagradost.${internalName}Plugin")
        result.add("${internalName}Plugin")
        result.addAll(scanDexCandidates(jar, internalName))
        return result.toList()
    }

    private fun scanDexCandidates(jar: File, internalName: String): List<String> {
        val out = LinkedHashSet<String>()
        val needle = internalName.lowercase()
        try {
            ZipFile(jar).use { zip ->
                val entries = zip.entries().asSequence()
                    .filter { it.name.endsWith(".dex") }
                    .toList()
                for (entry in entries) {
                    val bytes = zip.getInputStream(entry).readBytes()
                    parseDexClassNamesLowMem(bytes, needle, out)
                    if (out.size >= 30) break
                }
            }
        } catch (_: Throwable) {}
        return out.toList()
    }

    private fun parseDexClassNamesLowMem(dex: ByteArray, needleLower: String, out: MutableSet<String>) {
        if (dex.size < 112) return
        val stringIdsSize = readIntLE(dex, 56)
        val stringIdsOff = readIntLE(dex, 60)
        if (stringIdsSize <= 0 || stringIdsOff <= 0 || stringIdsOff + stringIdsSize * 4 > dex.size) return

        for (i in 0 until stringIdsSize) {
            val strOff = readIntLE(dex, stringIdsOff + i * 4)
            if (strOff <= 0 || strOff >= dex.size) continue

            var pos = strOff
            var b = dex[pos].toInt() and 0xFF
            while ((b and 0x80) != 0 && pos + 1 < dex.size) {
                pos++
                b = dex[pos].toInt() and 0xFF
            }
            pos++
            if (pos >= dex.size) continue
            if (dex[pos].toInt() != 'L'.code) continue

            var end = pos
            while (end < dex.size && dex[end].toInt() != 0) end++
            if (end <= pos + 2 || dex[end - 1].toInt() != ';'.code) continue

            val len = end - pos
            if (len > 250) continue

            val sb = StringBuilder(len)
            var j = pos
            while (j < end) {
                sb.append(dex[j].toInt().toChar())
                j++
            }
            val cls = sb.toString()
            val lower = cls.lowercase()
            if (lower.contains("plugin") ||
                lower.contains("provider") ||
                lower.contains("mainapi") ||
                lower.contains(needleLower) ||
                lower.contains("api")
            ) {
                val dotted = cls.substring(1, cls.length - 1).replace('/', '.')
                out.add(dotted)
                if (out.size >= 30) return
            }
        }
    }

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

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
            } catch (_: Throwable) {
                null
            }
            for (f in holder.declaredFields) {
                if (f.name == "INSTANCE") continue
                try {
                    f.isAccessible = true
                    val target = if (Modifier.isStatic(f.modifiers)) null else instance
                    addApiValues(f.get(target))
                } catch (_: Throwable) {}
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
                    withTimeoutOrNull(12000L) {
                        api.search(query) ?: emptyList()
                    } ?: emptyList()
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
                    log("HTTP ${it.code}")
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
