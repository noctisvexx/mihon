package tachiyomi.source.js

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Owns the installed JavaScript comic sources and exposes them as Mihon
 * sources. Installing, updating or removing a `.js` source rebuilds the list;
 * [AndroidSourceManager] merges it with the APK extension sources.
 */
@Inject
@SingleIn(AppScope::class)
class JsSourceManager(
    private val context: Context,
    private val network: NetworkHelper,
    private val store: JsSourceStore,
) {

    private val _installed = MutableStateFlow(store.installed())
    val installed: StateFlow<List<InstalledJsSource>> = _installed.asStateFlow()

    private val _repos = MutableStateFlow(store.repos())
    val repos: StateFlow<List<String>> = _repos.asStateFlow()

    private val _sources = MutableStateFlow<List<Source>>(emptyList())
    val sources: StateFlow<List<Source>> = _sources.asStateFlow()

    private var liveSources: List<VeneraJsSource> = emptyList()

    init {
        rebuildSources()
    }

    suspend fun fetchRepo(repoUrl: String): List<JsRepoSource> = store.fetchRepo(repoUrl)

    suspend fun install(repoUrl: String, entry: JsRepoSource) {
        store.install(repoUrl, entry)
        refresh()
    }

    suspend fun update(source: InstalledJsSource) {
        store.update(source)
        refresh()
    }

    fun uninstall(key: String) {
        store.uninstall(key)
        refresh()
    }

    fun setEnabled(key: String, enabled: Boolean) {
        store.setEnabled(key, enabled)
        refresh()
    }

    fun addRepo(repoUrl: String) {
        val repos = (store.repos() + repoUrl.trim()).distinct()
        store.saveRepos(repos)
        _repos.value = repos
    }

    fun removeRepo(repoUrl: String) {
        val repos = store.repos() - repoUrl
        store.saveRepos(repos)
        _repos.value = repos
    }

    fun sourceFor(key: String): VeneraJsSource? =
        liveSources.firstOrNull { it.info.key == key }

    private fun refresh() {
        _installed.value = store.installed()
        rebuildSources()
    }

    private fun rebuildSources() {
        val previous = liveSources
        liveSources = store.installed()
            .filter { it.enabled }
            .filter { store.scriptFile(it.key).exists() }
            .map { info ->
                VeneraJsSource(info, context, network, store.scriptFile(info.key))
            }
        _sources.value = liveSources
        previous.forEach { it.close() }
    }
}
