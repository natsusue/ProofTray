package org.prooftray.app.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.prooftray.app.domain.ColorLookSettings
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoEditTab
import org.prooftray.app.domain.activeEditEffects
import org.prooftray.app.domain.editSessionScopeNotice

@Composable
internal fun EditSessionBar(
    state: LibraryUiState, actions: LibraryActions, canEdit: Boolean, targetIds: Set<String>, onEdit: (PhotoEditTab) -> Unit
) {
    if (state.look.isIdentity && state.frame == null) return
    val effects = remember(state.look, state.frame, targetIds, state.assets) {
        val allowLog = !state.look.usesLog || state.assets.none { it.id in targetIds && it.format != MediaFormat.RAW }
        activeEditEffects(state.look, state.frame, allowLog)
    }
    val notice = remember(targetIds, state.sessionPhotoIds, effects) { editSessionScopeNotice(targetIds, state.sessionPhotoIds, effects) }
    Column {
        if (canEdit && notice != null) EditScopeBanner(notice, "清除沿用") {
            actions.onCommitEdit(if (effects.color) ColorLookSettings() else state.look, null, state.sessionPhotoIds)
        }
        Text("本次会话保留 · 成片导出时应用", Modifier.padding(start = 12.dp, top = 4.dp), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!state.look.isIdentity) EditSessionItem("调色 · ${state.look.name}", canEdit, { onEdit(PhotoEditTab.COLOR) }) {
                actions.onCommitEdit(ColorLookSettings(), state.frame, state.sessionPhotoIds)
            }
            state.frame?.let { frame ->
                EditSessionItem("边框 · ${frame.name}", canEdit, { onEdit(PhotoEditTab.FRAME) }) {
                    actions.onCommitEdit(state.look, null, state.sessionPhotoIds)
                }
            }
        }
    }
}

@Composable
internal fun EditScopeBanner(message: String, action: String, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, color = colors.secondaryContainer,
        contentColor = colors.onSecondaryContainer) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(message, Modifier.weight(1f).padding(vertical = 6.dp), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onClick, enabled = enabled, colors = ButtonDefaults.textButtonColors(contentColor = colors.onSecondaryContainer)) {
                Text(action)
            }
        }
    }
}

@Composable
private fun EditSessionItem(label: String, enabled: Boolean, onClick: () -> Unit, onClear: () -> Unit) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.widthIn(max = 180.dp)) {
                Text(label, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.labelMedium)
            }
            IconButton(onClick = onClear, modifier = Modifier.size(32.dp)) { AppIcon(AppGlyph.CLOSE, "清空$label") }
        }
    }
}
