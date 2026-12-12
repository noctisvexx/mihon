package eu.kanade.tachiyomi.ui.browse.js

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tachiyomi.source.js.InstalledJsSource
import tachiyomi.source.js.JsRepoSource
import tachiyomi.source.js.JsSourceManager

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class JsSourcesViewModel(
    private val jsSourceManager: JsSourceManager,
) : ViewModel() {

    data class State(
        val repos: List<String> = emptyList(),
        val selectedRepo: String? = null,
        val repoSources: List<JsRepoSource> = emptyList(),
        val installed: List<InstalledJsSource> = emptyList(),
        val loading: Boolean = false,
        val busyKeys: Set<String> = emptySet(),
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            jsSourceManager.repos.collect { repos ->
                _state.update { state ->
                    state.copy(
                        repos = repos,
                        selectedRepo = state.selectedRepo?.takeIf { it in repos }
                            ?: repos.firstOrNull(),
                    )
                }
                val selected = _state.value.selectedRepo
                if (selected != null && _state.value.repoSources.isEmpty()) {
                    refresh()
                }
            }
        }
        viewModelScope.launch {
            jsSourceManager.installed.collect { installed ->
                _state.update { it.copy(installed = installed) }
            }
        }
    }

    fun selectRepo(repoUrl: String) {
        _state.update { it.copy(selectedRepo = repoUrl, repoSources = emptyList()) }
        refresh()
    }

    fun refresh() {
        val repoUrl = _state.value.selectedRepo ?: return
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            runCatching { jsSourceManager.fetchRepo(repoUrl) }
                .onSuccess { sources ->
                    _state.update { it.copy(loading = false, repoSources = sources) }
                }
                .onFailure { error ->
                    _state.update {
                        it.copy(loading = false, error = error.message ?: error.toString())
                    }
                }
        }
    }

    fun addRepo(repoUrl: String) {
        val trimmed = repoUrl.trim()
        if (trimmed.isEmpty()) return
        jsSourceManager.addRepo(trimmed)
        selectRepo(trimmed)
    }

    fun removeRepo(repoUrl: String) {
        jsSourceManager.removeRepo(repoUrl)
    }

    fun install(entry: JsRepoSource) {
        val repoUrl = _state.value.selectedRepo ?: return
        viewModelScope.launch {
            setBusy(entry.key, true)
            runCatching { jsSourceManager.install(repoUrl, entry) }
                .onFailure { error ->
                    _state.update { it.copy(error = error.message ?: error.toString()) }
                }
            setBusy(entry.key, false)
        }
    }

    fun update(source: InstalledJsSource) {
        viewModelScope.launch {
            setBusy(source.key, true)
            runCatching { jsSourceManager.update(source) }
                .onFailure { error ->
                    _state.update { it.copy(error = error.message ?: error.toString()) }
                }
            setBusy(source.key, false)
        }
    }

    fun uninstall(key: String) {
        jsSourceManager.uninstall(key)
    }

    fun setEnabled(key: String, enabled: Boolean) {
        jsSourceManager.setEnabled(key, enabled)
    }

    fun dismissError() {
        _state.update { it.copy(error = null) }
    }

    private fun setBusy(key: String, busy: Boolean) {
        _state.update { state ->
            state.copy(
                busyKeys = if (busy) state.busyKeys + key else state.busyKeys - key,
            )
        }
    }
}
