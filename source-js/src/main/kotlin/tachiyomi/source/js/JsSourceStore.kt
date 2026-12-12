package tachiyomi.source.js

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Request
import java.io.File
import java.net.URI

/**
 * Persists JavaScript comic sources: repository urls and installed metadata in
 * preferences, the `.js` scripts themselves as files.
 */
@Inject
@SingleIn(AppScope::class)
class JsSourceStore(
    private val context: Context,
    private val network: NetworkHelper,
) {

    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private val json = Json { ignoreUnknownKeys = true }

    private val scriptsDir: File
        get() = File(context.filesDir, "js_sources").apply { mkdirs() }

    fun scriptFile(key: String): File = File(scriptsDir, "$key.js")

    fun repos(): List<String> {
        val stored = preferences.getString(KEY_REPOS, null)
        return if (stored == null) {
            listOf(DEFAULT_REPO_URL)
        } else {
            json.decodeFromString<List<String>>(stored)
        }
    }

    fun saveRepos(repos: List<String>) {
        preferences.edit().putString(KEY_REPOS, json.encodeToString(repos)).apply()
    }

    fun installed(): List<InstalledJsSource> {
        val stored = preferences.getString(KEY_INSTALLED, null) ?: return emptyList()
        return runCatching { json.decodeFromString<List<InstalledJsSource>>(stored) }
            .getOrDefault(emptyList())
    }

    fun saveInstalled(sources: List<InstalledJsSource>) {
        preferences.edit().putString(KEY_INSTALLED, json.encodeToString(sources)).apply()
    }

    /** Fetches and parses a repository index. */
    suspend fun fetchRepo(repoUrl: String): List<JsRepoSource> {
        val body = fetchText(repoUrl)
        return json.decodeFromString<List<JsRepoSource>>(body)
    }

    /** Downloads a source script and stores it, returning the installed metadata. */
    suspend fun install(repoUrl: String, entry: JsRepoSource): InstalledJsSource {
        val scriptUrl = entry.url ?: resolveRelative(
            repoUrl,
            entry.scriptFileName
                ?: error("Source ${entry.name} has no script file"),
        )
        val script = fetchText(scriptUrl)
        withContext(Dispatchers.IO) {
            scriptFile(entry.key).writeText(script)
        }
        val installed = InstalledJsSource(
            key = entry.key,
            name = entry.name,
            version = entry.version,
            repoUrl = repoUrl,
            scriptUrl = scriptUrl,
            description = entry.description,
        )
        saveInstalled(installed().filterNot { it.key == entry.key } + installed)
        return installed
    }

    suspend fun update(source: InstalledJsSource): InstalledJsSource {
        val script = fetchText(source.scriptUrl)
        withContext(Dispatchers.IO) {
            scriptFile(source.key).writeText(script)
        }
        return source
    }

    fun uninstall(key: String) {
        scriptFile(key).delete()
        saveInstalled(installed().filterNot { it.key == key })
    }

    fun setEnabled(key: String, enabled: Boolean) {
        saveInstalled(installed().map { if (it.key == key) it.copy(enabled = enabled) else it })
    }

    private suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).build()
        network.client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code} for $url" }
            response.body.string()
        }
    }

    private fun resolveRelative(base: String, relative: String): String {
        return URI(base).resolve(relative).toString()
    }

    companion object {
        const val DEFAULT_REPO_URL =
            "https://raw.githubusercontent.com/venera-app/venera-configs/master/index.json"

        private const val PREFERENCES_NAME = "js_sources"
        private const val KEY_REPOS = "repos"
        private const val KEY_INSTALLED = "installed"
    }
}
