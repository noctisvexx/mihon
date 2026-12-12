package eu.kanade.tachiyomi.ui.browse.js

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.TabContent
import tachiyomi.i18n.MR

@Composable
fun jsSourcesTab(): TabContent {
    val viewModel = metroViewModel<JsSourcesViewModel>()
    return TabContent(
        titleRes = MR.strings.label_js_sources,
        content = { contentPadding, _ ->
            JsSourcesScreen(viewModel, contentPadding)
        },
    )
}

@Composable
private fun JsSourcesScreen(
    viewModel: JsSourcesViewModel,
    contentPadding: PaddingValues,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var newRepoUrl by remember { mutableStateOf("") }
    val installedByKey = state.installed.associateBy { it.key }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Venera JS 源仓库",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "添加 index.json 仓库地址后，可直接安装 .js 漫画源，无需安装 APK 扩展。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = newRepoUrl,
                        onValueChange = { newRepoUrl = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("仓库地址 (index.json)") },
                        singleLine = true,
                    )
                    Button(
                        onClick = {
                            viewModel.addRepo(newRepoUrl)
                            newRepoUrl = ""
                        },
                    ) {
                        Text("添加")
                    }
                }
                state.repos.forEach { repo ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { viewModel.selectRepo(repo) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = (if (repo == state.selectedRepo) "● " else "○ ") + repo,
                                maxLines = 2,
                            )
                        }
                        TextButton(onClick = { viewModel.removeRepo(repo) }) {
                            Text("删除")
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "共 ${state.repoSources.size} 个源，已安装 ${state.installed.size} 个",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = viewModel::refresh) {
                        Text("刷新")
                    }
                }
                state.error?.let { error ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = error,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = viewModel::dismissError) {
                            Text("关闭")
                        }
                    }
                }
            }
            HorizontalDivider()
        }

        if (state.loading) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }
        }

        items(state.repoSources, key = { it.key }) { entry ->
            val installed = installedByKey[entry.key]
            val busy = entry.key in state.busyKeys
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = entry.name, style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = listOfNotNull(
                                entry.version.takeIf { it.isNotBlank() }?.let { "v$it" },
                                entry.description,
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (installed == null) {
                        Button(
                            onClick = { viewModel.install(entry) },
                            enabled = !busy,
                        ) {
                            Text(if (busy) "安装中…" else "安装")
                        }
                    } else {
                        Switch(
                            checked = installed.enabled,
                            onCheckedChange = { viewModel.setEnabled(entry.key, it) },
                        )
                    }
                }
                if (installed != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { viewModel.update(installed) },
                            enabled = !busy,
                        ) {
                            Text(if (busy) "更新中…" else "更新")
                        }
                        OutlinedButton(onClick = { viewModel.uninstall(entry.key) }) {
                            Text("卸载")
                        }
                    }
                }
            }
            HorizontalDivider()
        }
    }
}
