package org.prooftray.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoGroup
import org.prooftray.app.domain.applyTagEdits
import org.prooftray.app.domain.parseTagAdditions
import org.prooftray.app.domain.summarizeTags

@Composable
internal fun GroupDialog(
    group: PhotoGroup, selectedIds: Set<String>, onToggle: (String) -> Unit, originalOf: (PhotoAsset) -> OriginalState,
    onPreview: (String) -> Unit, onDismiss: () -> Unit
) {
    AppSheet("分组 · ${group.members.size} 项", onDismiss, scrollable = false,
        actions = { TextButton(onClick = onDismiss) { Text("完成") } }) {
        LazyVerticalGrid(columns = GridCells.Adaptive(120.dp), modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(group.members, key = { it.id }) { asset ->
                PhotoCard(asset, asset.id in selectedIds, { onToggle(asset.id) }, onOpen = { onPreview(asset.id) },
                    badge = originalOf(asset).badge, showFormat = true, showSelection = true)
            }
        }
    }
}

@Composable
internal fun SavedFiltersDialog(state: LibraryUiState, actions: LibraryActions, onDismiss: () -> Unit) {
    var pendingDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("已保存的筛选") },
        text = {
            if (state.savedFilters.isEmpty()) Text("设置筛选条件后，在“更多 → 保存当前筛选”中保存，之后可在这里一键套用。")
            else LazyColumn(modifier = Modifier.height(360.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(state.savedFilters, key = { it.id }) { saved ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (pendingDeleteId == saved.id) {
                            Text(saved.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { pendingDeleteId = null; actions.onDeleteSavedFilter(saved.id) }) {
                                Text("确认删除", color = MaterialTheme.colorScheme.error)
                            }
                            TextButton(onClick = { pendingDeleteId = null }) { Text("取消") }
                        } else {
                            TextButton(modifier = Modifier.weight(1f), onClick = { actions.onFilterChange(saved.spec); onDismiss() }) {
                                Text(saved.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            TextButton(onClick = { pendingDeleteId = saved.id }) { Text("删除") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun TagEditorDialog(photos: List<PhotoAsset>, onConfirm: (Set<String>, Set<String>, Set<String>) -> Unit, onDismiss: () -> Unit) {
    val summary = remember(photos) { summarizeTags(photos) }
    var input by rememberSaveable { mutableStateOf("") }
    var removed by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val add = remember(input) { parseTagAdditions(input) }
    val addKeys = remember(add) { add.mapTo(hashSetOf()) { it.lowercase(Locale.ROOT) } }
    val remove = removed.toSet()
    val additions = applyTagEdits(summary.common, add, emptySet()) - summary.common
    val changed = photos.isNotEmpty() && (applyTagEdits(summary.common, add, remove) != summary.common || removed.any { it in summary.partial })
    AlertDialog(onDismissRequest = onDismiss, title = { Text("编辑 ${photos.size} 张的标签") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (tag in summary.common + summary.partial.keys) {
                        val key = tag.lowercase(Locale.ROOT)
                        val keeping = tag !in remove || key in addKeys
                        val label = summary.partial[tag]?.let { "$tag · $it/${photos.size}" } ?: tag
                        InputChip(selected = keeping, onClick = {
                            if (keeping && key in addKeys) input = add.filterNot { it.lowercase(Locale.ROOT) == key }.joinToString("，")
                            removed = ArrayList(if (keeping) remove + tag else remove - tag)
                        }, label = { Text(label) }, trailingIcon = {
                            if (keeping) AppIcon(AppGlyph.CLOSE, "移除 $tag") else AppIcon(AppGlyph.UNDO, "撤销移除 $tag")
                        })
                    }
                }
                OutlinedTextField(input, { input = it }, modifier = Modifier.fillMaxWidth(), label = { Text("添加标签（逗号、顿号或分号分隔）") },
                    singleLine = true)
                if (additions.isNotEmpty()) Text("将添加：${additions.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = changed, onClick = { onConfirm(photos.mapTo(linkedSetOf()) { it.id }, add, remove); onDismiss() }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
internal fun TextEntryDialog(
    title: String, label: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(title) },
        text = { OutlinedTextField(text, { text = it }, label = { Text(label) }, singleLine = true) },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = { onConfirm(text.trim()); onDismiss() }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

