package com.nexus.stream

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList

data class StremioCatalog(val type: String, val id: String, val name: String)

data class StremioAddon(
    val manifestUrl: String,
    val baseUrl: String,
    var name: String,
    var logo: String?,
    var description: String,
    val resources: List<String>,
    val types: List<String>,
    val catalogs: List<StremioCatalog>
)

data class StremioMeta(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val description: String?,
    val addonName: String
)

data class StremioStream(
    val addonName: String,
    val name: String,
    val title: String,
    val description: String,
    val url: String?,
    val externalUrl: String?,
    val infoHash: String?
)

class StremioManager(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("nexus_stremio", Context.MODE_PRIVATE)
    private val http get() = App.httpClient

    val addons = CopyOnWriteArrayList<StremioAddon>()

    init {
        loadAddons()
    }

    private fun normalizeManifestUrl(raw: String): String {
        var u = raw.trim().replace(Regex("\\s+"), "")
        u = u.replace(
            Regex("^https://github\\.com/([^/]+/[^/]+)/blob/"),
            "https://raw.githubusercontent.com/$1/"
        )
        if (!u.endsWith("manifest.json")) {
            u = u.trimEnd('/') + "/manifest.json"
        }
        return u
    }

    private fun baseUrlFromManifest(manifestUrl: String): String {
        return if (manifestUrl.endsWith("/manifest.json")) {
            manifestUrl.removeSuffix("/manifest.json")
        } else manifestUrl.substringBeforeLast('/')
    }

    private fun loadAddons() {
        try {
            val raw = prefs.getString("addons", null) ?: run {
                // Default Cinemeta addon যোগ করি
                Thread { addAddonInternal("https://v3-cinemeta.strem.io/manifest.json") }.start()
                return
            }
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val catalogs = mutableListOf<StremioCatalog>()
                val catArr = o.optJSONArray("catalogs")
                if (catArr != null) {
                    for (j in 0 until catArr.length()) {
                        val c = catArr.getJSONObject(j)
                        catalogs.add(
                            StremioCatalog(
                                type = c.optString("type", "movie"),
                                id = c.optString("id", "top"),
                                name = c.optString("name", "Catalog")
                            )
                        )
                    }
                }
                val res = mutableListOf<String>()
                val resArr = o.optJSONArray("resources")
                if (resArr != null) for (j in 0 until resArr.length()) res.add(resArr.getString(j))

                val types = mutableListOf<String>()
                val typeArr = o.optJSONArray("types")
                if (typeArr != null) for (j in 0 until typeArr.length()) types.add(typeArr.getString(j))

                addons.add(
                    StremioAddon(
                        manifestUrl = o.getString("manifestUrl"),
                        baseUrl = o.getString("baseUrl"),
                        name = o.optString("name", "Stremio Addon"),
                        logo = o.optString("logo", "").takeIf { it.isNotBlank() },
                        description = o.optString("description", ""),
                        resources = res,
                        types = types,
                        catalogs = catalogs
                    )
                )
            }
        } catch (_: Throwable) {}
        if (addons.isEmpty()) {
            Thread { addAddonInternal("https://v3-cinemeta.strem.io/manifest.json") }.start()
        }
    }

    private fun saveAddons() {
        try {
            val arr = JSONArray()
            for (a in addons) {
                val o = JSONObject()
                o.put("manifestUrl", a.manifestUrl)
                o.put("baseUrl", a.baseUrl)
                o.put("name", a.name)
                o.put("logo", a.logo ?: "")
                o.put("description", a.description)
                o.put("resources", JSONArray(a.resources))
                o.put("types", JSONArray(a.types))
                val catArr = JSONArray()
                for (c in a.catalogs) {
                    catArr.put(JSONObject().apply {
                        put("type", c.type); put("id", c.id); put("name", c.name)
                    })
                }
                o.put("catalogs", catArr)
                arr.put(o)
            }
            prefs.edit().putString("addons", arr.toString()).apply()
        } catch (_: Throwable) {}
    }

    private suspend fun addAddonInternal(url: String): Boolean = withContext(Dispatchers.IO) {
        val manifestUrl = normalizeManifestUrl(url)
        if (addons.any { it.manifestUrl == manifestUrl }) return@withContext true
        try {
            val body = httpGet(manifestUrl) ?: return@withContext false
            val o = JSONObject(body)
            val res = mutableListOf<String>()
            val resArr = o.optJSONArray("resources")
            if (resArr != null) {
                for (i in 0 until resArr.length()) {
                    val v = resArr.opt(i)
                    if (v is String) res.add(v)
                    else if (v is JSONObject) res.add(v.optString("name", ""))
                }
            }
            val types = mutableListOf<String>()
            val typeArr = o.optJSONArray("types")
            if (typeArr != null) for (i in 0 until typeArr.length()) types.add(typeArr.getString(i))

            val catalogs = mutableListOf<StremioCatalog>()
            val catArr = o.optJSONArray("catalogs")
            if (catArr != null) {
                for (i in 0 until catArr.length()) {
                    val c = catArr.getJSONObject(i)
                    catalogs.add(
                        StremioCatalog(
                            type = c.optString("type", "movie"),
                            id = c.optString("id", "top"),
                            name = c.optString("name", "Catalog")
                        )
                    )
                }
            }

            val addon = StremioAddon(
                manifestUrl = manifestUrl,
                baseUrl = baseUrlFromManifest(manifestUrl),
                name = o.optString("name", "Stremio Addon"),
                logo = o.optString("logo", "").takeIf { it.isNotBlank() },
                description = o.optString("description", ""),
                resources = res,
                types = types,
                catalogs = catalogs
            )
            addons.add(addon)
            saveAddons()
            true
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun addAddon(url: String): Boolean = addAddonInternal(url)

    fun deleteAddon(manifestUrl: String) {
        addons.removeAll { it.manifestUrl == manifestUrl }
        saveAddons()
    }

    suspend fun searchMeta(query: String): List<StremioMeta> = coroutineScope {
        val q = query.trim()
        if (q.isEmpty()) return@coroutineScope emptyList()
        val encoded = try { URLEncoder.encode(q, "UTF-8") } catch (_: Throwable) { q.replace(" ", "%20") }

        addons.filter { it.resources.contains("catalog") }.map { addon ->
            async(Dispatchers.IO) {
                val found = mutableListOf<StremioMeta>()
                val targetCatalogs = addon.catalogs.filter { it.type == "movie" || it.type == "series" }
                    .ifEmpty { listOf(StremioCatalog("movie", "top", "Top")) }
                for (cat in targetCatalogs.take(3)) {
                    val urls = listOf(
                        "${addon.baseUrl}/catalog/${cat.type}/${cat.id}/search=$encoded.json",
                        "${addon.baseUrl}/catalog/${cat.type}/${cat.id}.json"
                    )
                    for (u in urls) {
                        try {
                            val body = httpGet(u) ?: continue
                            val o = JSONObject(body)
                            val metas = o.optJSONArray("metas") ?: continue
                            for (i in 0 until metas.length()) {
                                val m = metas.getJSONObject(i)
                                val name = m.optString("name", "")
                                if (u.endsWith(".json") && !u.contains("/search=") &&
                                    !name.contains(q, true)
                                ) continue
                                found.add(
                                    StremioMeta(
                                        id = m.optString("id"),
                                        type = m.optString("type", cat.type),
                                        name = name,
                                        poster = m.optString("poster", "").takeIf { it.isNotBlank() },
                                        description = m.optString("description", "").takeIf { it.isNotBlank() },
                                        addonName = addon.name
                                    )
                                )
                            }
                            if (found.isNotEmpty()) break
                        } catch (_: Throwable) {}
                    }
                }
                found
            }
        }.awaitAll().flatten().distinctBy { "${it.type}:${it.id}" }
    }

    suspend fun getStreams(type: String, id: String): List<StremioStream> = coroutineScope {
        val encId = try { URLEncoder.encode(id, "UTF-8") } catch (_: Throwable) { id }
        addons.filter { it.resources.contains("stream") }.map { addon ->
            async(Dispatchers.IO) {
                val list = mutableListOf<StremioStream>()
                try {
                    val url = "${addon.baseUrl}/stream/$type/$encId.json"
                    val body = httpGet(url) ?: return@async emptyList()
                    val o = JSONObject(body)
                    val streams = o.optJSONArray("streams") ?: return@async emptyList()
                    for (i in 0 until streams.length()) {
                        val s = streams.getJSONObject(i)
                        val name = s.optString("name", "")
                        val title = s.optString("title", "")
                        val desc = s.optString("description", "")
                        val streamUrl = s.optString("url", "").takeIf { it.isNotBlank() }
                        val extUrl = s.optString("externalUrl", "").takeIf { it.isNotBlank() }
                        val hash = s.optString("infoHash", "").takeIf { it.isNotBlank() }
                        if (streamUrl != null || extUrl != null) {
                            list.add(
                                StremioStream(
                                    addonName = addon.name,
                                    name = name,
                                    title = title,
                                    description = desc,
                                    url = streamUrl,
                                    externalUrl = extUrl,
                                    infoHash = hash
                                )
                            )
                        }
                    }
                } catch (_: Throwable) {}
                list
            }
        }.awaitAll().flatten()
    }

    private fun httpGet(url: String): String? {
        return try {
            val req = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Throwable) { null }
    }
}
