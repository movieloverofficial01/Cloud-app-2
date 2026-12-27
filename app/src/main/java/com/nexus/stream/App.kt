package com.nexus.stream

import android.app.Application
import android.content.Context
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class App : Application() {
    lateinit var pluginManager: PluginManager
        private set

    override fun onCreate() {
        super.onCreate()
        File(filesDir, "plugins").mkdirs()
        httpClient = buildHttpClient()
        pluginManager = PluginManager(this)
    }

    companion object {
        const val PREFS = "nexus_prefs"
        const val KEY_REPOS = "repos_json"
        lateinit var httpClient: OkHttpClient

        fun normalizeUrl(u: String): String {
            var url = u.trim().replace(Regex("\\s+"), "")
            url = url.replace(
                Regex("^https://github\\.com/([^/]+/[^/]+)/blob/"),
                "https://raw.githubusercontent.com/$1/"
            )
            return url
        }

        fun saveRepos(ctx: Context, json: String) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_REPOS, json).apply()
        }

        fun loadRepos(ctx: Context): String? {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_REPOS, null)
        }

        private fun buildHttpClient(): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(25, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)

            // CloudflareKiller
            val cfNames = listOf(
                "com.lagradost.cloudstream3.network.CloudflareKiller",
                "com.lagradost.cloudstream3.utils.CloudflareKiller"
            )
            for (name in cfNames) {
                try {
                    val cls = Class.forName(name)
                    val inst = cls.getDeclaredConstructor().newInstance()
                    if (inst is Interceptor) {
                        builder.addInterceptor(inst)
                        break
                    }
                } catch (_: Throwable) {}
            }

            // Cookies
            val cookieNames = listOf(
                "com.lagradost.cloudstream3.network.Cookies",
                "com.lagradost.cloudstream3.utils.Cookies"
            )
            for (name in cookieNames) {
                try {
                    val cls = Class.forName(name)
                    val inst = cls.getDeclaredConstructor().newInstance()
                    if (inst is CookieJar) {
                        builder.cookieJar(inst)
                        break
                    }
                } catch (_: Throwable) {}
            }

            builder.addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
                    )
                    .build()
                chain.proceed(req)
            }

            return builder.build()
        }
    }
}
