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

    @Volatile var onUpdate: (() -> Unit)? = null
    @Volatile var onLog: ((String) -> Unit)? = null

    fun apiCount() = mainApis.size
    fun pluginCount() = loadedNames.size
    fun allApis(): List<MainAPI> = mainApis.toList()
    fun logs(): List<String> = logs.toList()

    private fun log(msg: String) {
        logs.add(msg)
        if (logs.size > 250) logs.removeAt(0)
        onLog?.invoke(msg)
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
                if (jar.length() < 1000 || scanDexClasses(jar).isEmpty()) {
                    jar.delete()
                }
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
            val candidates = findClassCandidates(jar, internalName)

            var lastError: String? = null
            for (className in candidates) {
                try {
                    val clazz = loader.loadClass(className)

                    if (BasePlugin::class.java.isAssignableFrom(clazz)) {
                        val plugin = clazz.getDeclaredConstructor().newInstance() as BasePlugin
                        setPluginContext(plugin, ctx)
                        plugin.load()
                        plugins[displayName] = plugin
                        loadedNames.add(displayName)
                        collectApisFromHolder()
                        collectApisFromPlugin(plugin)
                        log("OK: $displayName -> ${clazz.name} (APIs: ${mainApis.size})")
                        return
                    }

                    if (MainAPI::class.java.isAssignableFrom(clazz)) {
                        val api = clazz.getDeclaredConstructor().newInstance() as MainAPI
                        addApi(api)
                        loadedNames.add(displayName)
                        log("OK(MainAPI): $displayName -> ${clazz.name}")
                        return
                    }
                } catch (t: Throwable) {
                    if (lastError == null) {
                        lastError = "$className: ${t.javaClass.simpleName}: ${t.message}"
                    }
                }
            }

            log("FAIL $displayName: ${lastError ?: "no matching class"}")
        } catch (t: Throwable) {
            log("FAIL $displayName: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun findClassCandidates(jar: File, internalName: String): List<String> {
        val result = LinkedHashSet<String>()
        result.add(internalName)
        result.add("com.lagradost.$internalName")
        result.add("com.lagradost.${internalName}Plugin")
        result.add("${internalName}Plugin")
        result.add("com.lagradost.plugins.$internalName")

        val scanned = scanDexClasses(jar)
        val needle = internalName.lowercase()

        val sorted = scanned
            .filterNot {
                it.startsWith("com.lagradost.cloudstream3.") && !it.lowercase().contains(needle)
            }
            .sortedByDescending { cls ->
                val lower = cls.lowercase()
                when {
                    lower == needle -> 100
                    lower.endsWith(".$needle") -> 95
                    lower.endsWith("${needle}plugin") -> 90
                    lower.contains(needle) -> 85
                    lower.endsWith("plugin") || lower.endsWith("provider") -> 70
                    lower.contains("plugin") || lower.contains("provider") -> 60
                    lower.endsWith("api") -> 40
                    !cls.contains('$') -> 10
                    else -> 0
                }
            }

        result.addAll(sorted.take(150))
        return result.toList()
    }

    private fun scanDexClasses(jar: File): List<String> {
        val classes = LinkedHashSet<String>()
        try {
            ZipFile(jar).use { zip ->
                val entries = zip.entries().toList()
                    .filter { it.name.endsWith(".dex") }
                    .sortedBy { it.name }
                for (entry in entries) {
                    val bytes = zip.getInputStream(entry).readBytes()
                    parseDexClasses(bytes, classes)
                }
            }
        } catch (_: Throwable) {
            try {
                val bytes = jar.readBytes()
                if (bytes.size > 112 && bytes[0].toInt() == 'd'.code) {
                    parseDexClasses(bytes, classes)
                }
            } catch (_: Throwable) {}
        }
        return classes.toList()
    }

    private fun parseDexClasses(dex: ByteArray, out: MutableSet<String>) {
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
            if ((dex[pos].toInt() and 0xFF) != 'L'.code) continue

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
                val dotted = raw.substring(1, raw.length - 1).replace('/', '.')
                out.add(dotted)
            }
        }
    }

    private fun readIntLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun initCloudstreamContext() {
        try {
            val holder = Class.forName("com.lagradost.cloudstream3.APIHolder")
            val inst = try {
                holder.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            } catch (_: Throwable) { null }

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

        val contextClasses = listOf(
            "com.lagradost.cloudstream3.CommonActivity",
            "com.lagradost.cloudstream3.CloudstreamApp",
            "com.lagradost.cloudstream3.utils.AppUtils"
        )
        for (name in contextClasses) {
            try {
                val cls = Class.forName(name)
                val inst = try {
                    cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
                } catch (_: Throwable) { null }
                for (f in cls.declaredFields) {
                    try {
                        if (Context::class.java.isAssignableFrom(f.type)) {
                            f.isAccessible = true
                            val target = if (Modifier.isStatic(f.modifiers)) null else inst
                            f.set(target, ctx)
                        }
                    } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }

        try {
            val appCls = Class.forName("com.lagradost.cloudstream3.app")
            val inst = try {
                appCls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            } catch (_: Throwable) { null }

            for (m in appCls.declaredMethods) {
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
                    val res = withTimeoutOrNull(12000L) {
                        api.search(query) ?: emptyList()
                    } ?: emptyList()
                    if (res.isNotEmpty()) log("${api.name}: ${res.size} results")
                    res
                } catch (t: Throwable) {
                    log("Search fail ${api.name}: ${t.javaClass.simpleName}: ${t.message}")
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
