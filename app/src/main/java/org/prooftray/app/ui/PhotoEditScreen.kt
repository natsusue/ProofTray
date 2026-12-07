package org.prooftray.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.prooftray.app.AppLaunch
import org.prooftray.app.AppTarget
import org.prooftray.app.domain.ColorLookSettings
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoEditTab
import org.prooftray.app.domain.photoEditSession

internal typealias PhotoEditMenuContent = @Composable (closeMenu: () -> Unit) -> Unit
internal typealias PhotoEditHeaderContent = @Composable (PhotoEditMenuContent?) -> Unit

/** The retained session owns drafts/history; this dialog owns preview buffers and views. Drafts are never written to disk. */
@Composable
internal fun PhotoEditScreen(
    assets: List<PhotoAsset>, session: PhotoEditorState, state: LibraryUiState, actions: LibraryActions,
    launch: AppLaunch?, onLaunchHandled: (String) -> Unit, onNavigate: (AppTarget, String?) -> Unit, onDismiss: () -> Unit
) {
    val allowLog = assets.all { it.format == MediaFormat.RAW }
    var draftLook by session.look
    var draftFrame by session.frame
    var draftLookKey by session.lookKey
    var awaitingImport by session.awaitingImport
    var tab by session.tab
    var index by session.index
    var reload by session.reload
    var exporting by session.exporting
    var exportDraft by session.exportDraft
    var confirmingClose by session.confirmingClose
    var ready by remember { mutableStateOf(false) }
    val frameScope = rememberCoroutineScope()
    val frameSnackbar = remember { SnackbarHostState() }
    var pendingDestination by rememberSaveable { mutableStateOf<AppTarget?>(null) }
    var pendingPhotoId by rememberSaveable { mutableStateOf<String?>(null) }
    val currentIndex = index.coerceIn(0, assets.lastIndex)
    LaunchedEffect(assets.size) { session.clampIndex(assets.size) }
    val asset = assets[currentIndex]
    var metadataOverride by remember(asset.uri, reload) { mutableStateOf<Map<String, String>?>(null) }
    val frameState by session.frameState
    val editor = frameState.getOrNull()
    var seenDeletions by session.seenDeletions
    LaunchedEffect(state.deletedFrameTemplateIds) {
        val deleted = state.deletedFrameTemplateIds - seenDeletions
        if (draftFrame?.id in deleted) { editor?.clear(); draftFrame = null }
        seenDeletions = state.deletedFrameTemplateIds
    }
    LaunchedEffect(state.luts, state.removedLuts, allowLog) {
        if ((!allowLog && draftLook.usesLog) ||
            (draftLook.lutId != null && (state.luts + state.removedLuts).none { it.id == draftLook.lutId })) {
            session.changeLook(draftLook.withoutLut()); draftLookKey = null
        }
    }
    LaunchedEffect(state.colorImportRevision) {
        if (awaitingImport != null && awaitingImport != state.colorImportRevision) {
            val imported = state.luts.firstOrNull { it.look().lutKey == state.importedLookKey }?.look()
                ?: state.colorPresets.firstOrNull { "preset:${it.id}" == state.importedLookKey }?.look
            if (imported != null && imported.usage.unavailableReason == null && (allowLog || !imported.usesLog)) {
                session.changeLook(if (state.importedLookKey?.startsWith("lut:") == true) draftLook.withLut(imported) else imported)
                draftLookKey = state.importedLookKey
            }
            awaitingImport = null
        }
    }
    fun commit() {
        session.endColorGesture()
        editor?.endGesture()
        val committed = photoEditSession(draftLook, draftFrame)
        actions.onCommitEdit(committed.look ?: ColorLookSettings(), committed.frame, assets.mapTo(linkedSetOf()) { it.id })
    }
    fun finishClose() {
        onDismiss()
        pendingDestination?.let { onNavigate(it, pendingPhotoId) }
    }
    fun close() { if (session.requestClose()) finishClose() }
    fun cancelClose() { confirmingClose = false; pendingDestination = null; pendingPhotoId = null }
    LaunchedEffect(launch?.id) {
        if (launch != null) {
            pendingDestination = launch.target
            pendingPhotoId = launch.photoId
            onLaunchHandled(launch.id)
            exporting = false
            close()
        }
    }
    fun switchTo(value: PhotoEditTab) { session.endColorGesture(); editor?.endGesture(); tab = value; ready = false }
    val sources = rememberPhotoEditSource(asset, reload)
    val graded = key(asset.uri, reload) { rememberGradedPhoto(sources, draftLook, tab == PhotoEditTab.FRAME || sources.raw) }
    val holder = rememberSaveableStateHolder()
    val header: PhotoEditHeaderContent = { extra ->
        val color = tab == PhotoEditTab.COLOR
        val frameEditor = editor?.takeIf { !color && !it.busy }
        val edited = buildSet {
            if (!draftLook.isIdentity) add(PhotoEditTab.COLOR)
            if (draftFrame != null) add(PhotoEditTab.FRAME)
        }
        PhotoEditHeader(tab, edited, ready && editor?.busy != true, draftFrame != null && editor?.busy != true,
            canUndo = if (color) session.canUndoColor else frameEditor?.canUndo == true,
            canRedo = if (color) session.canRedoColor else frameEditor?.canRedo == true,
            onClose = ::close, onTab = ::switchTo,
            onUndo = { if (color) session.undoColor() else frameEditor?.undo() },
            onRedo = { if (color) session.redoColor() else frameEditor?.redo() },
            onExport = { session.endColorGesture(); editor?.endGesture(); exporting = true },
            onResetLook = { session.endColorGesture(); session.changeLook(ColorLookSettings()); draftLookKey = null },
            onClearFrame = { editor?.clear(); draftFrame = null }, extraMenu = extra)
    }
    val pager: @Composable BoxScope.() -> Unit = {
        PhotoEditPager(currentIndex, assets.size, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)) { next ->
            editor?.endGesture(); editor?.selectedId = null; index = next; ready = false
        }
    }
    BackHandler(enabled = !exporting && !confirmingClose, onBack = ::close)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(Modifier.fillMaxSize()) {
                key(asset.uri, reload) {
                    holder.SaveableStateProvider(tab) {
                        if (tab == PhotoEditTab.COLOR) ColorEditor(asset, state, actions, draftLook, {
                            session.changeLook(it); if (it.isIdentity) draftLookKey = null
                        }, draftLookKey, { draftLookKey = it }, onImport = {
                            awaitingImport = state.colorImportRevision; actions.onImportColor()
                        },
                            photos = sources, graded = graded, allowLog = allowLog,
                            onGesture = { if (it) session.beginColorGesture() else session.endColorGesture() },
                            onReady = { ready = it }, onRetry = { reload++; ready = false }, header = header, pager = pager)
                        else if (editor != null) FrameEditorScreen(asset, graded, metadataOverride ?: sources.values, editor, state, actions,
                            operationScope = frameScope, snackbar = frameSnackbar,
                            onMetadataChanged = { metadataOverride = it },
                            onReady = { ready = it && graded.renderedLook == draftLook }, onRetry = { reload++; ready = false },
                            header = header, pager = pager)
                        else {
                            header(null)
                            FrameEditorLoadError(frameState.exceptionOrNull()?.message ?: "无法读取边框模板",
                                onRetry = session::retryFrame, onDismiss = { switchTo(PhotoEditTab.COLOR) })
                        }
                    }
                }
            }
            NoticeHost(state, actions, !exporting && !confirmingClose, { action ->
                pendingDestination = action.action?.appTarget()
                pendingPhotoId = action.photoId
                close()
            }, Modifier.align(Alignment.BottomCenter), frameSnackbar)
        }
    }
    if (exporting) ExportDialog(assets, draftLook, draftFrame, state, actions, sessionPhotoIds = null,
        onChange = { target, choices -> exportDraft = choices; exporting = false; switchTo(target) }, onExport = { options, directory ->
            commit(); actions.onExportPhotos(assets.mapTo(linkedSetOf()) { it.id }, options, directory); onDismiss()
        }, onDismiss = { exporting = false; exportDraft = null }, initial = exportDraft)
    if (confirmingClose) AlertDialog(onDismissRequest = ::cancelClose, title = { Text("保留修改？") },
        text = { Text("可以保留本次编辑，或放弃修改并关闭。") }, confirmButton = {
            TextButton(onClick = { confirmingClose = false; commit(); finishClose() }) { Text("保留修改") }
        }, dismissButton = {
            Row {
                TextButton(onClick = { confirmingClose = false; finishClose() }) { Text("放弃修改") }
                TextButton(onClick = ::cancelClose) { Text("取消") }
            }
        })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhotoEditHeader(
    tab: PhotoEditTab, edited: Set<PhotoEditTab>, ready: Boolean, canClearFrame: Boolean, canUndo: Boolean, canRedo: Boolean,
    onClose: () -> Unit, onTab: (PhotoEditTab) -> Unit, onUndo: () -> Unit, onRedo: () -> Unit, onExport: () -> Unit,
    onResetLook: () -> Unit, onClearFrame: () -> Unit, extraMenu: PhotoEditMenuContent?
) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose) { AppIcon(AppGlyph.CLOSE, "关闭编辑") }
        SingleChoiceSegmentedButtonRow(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            PhotoEditTab.entries.forEachIndexed { index, item ->
                SegmentedButton(selected = tab == item, onClick = { onTab(item) }, shape = SegmentedButtonDefaults.itemShape(index, 2),
                    icon = {}) {
                    Box {
                        Text(item.label, maxLines = 1)
                        if (item in edited) Box(Modifier.align(Alignment.TopEnd).offset(x = 7.dp, y = (-1).dp).size(6.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape).semantics { contentDescription = "已修改" })
                    }
                }
            }
        }
        IconButton(onClick = onUndo, enabled = canUndo, modifier = Modifier.size(40.dp)) { AppIcon(AppGlyph.UNDO, "撤销") }
        IconButton(onClick = onRedo, enabled = canRedo, modifier = Modifier.size(40.dp)) { AppIcon(AppGlyph.REDO, "重做") }
        Button(onClick = onExport, enabled = ready, contentPadding = PaddingValues(horizontal = 16.dp)) { Text("导出") }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(40.dp)) { AppIcon(AppGlyph.MORE, "编辑选项") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("还原调色") }, onClick = { menu = false; onResetLook() })
                DropdownMenuItem(text = { Text("移除边框") }, enabled = canClearFrame, onClick = { menu = false; onClearFrame() })
                extraMenu?.let { HorizontalDivider(); it { menu = false } }
            }
        }
    }
}

@Composable
internal fun EditPhotoLabel(name: String, detail: String?, modifier: Modifier = Modifier) {
    Row(modifier.widthIn(max = 240.dp).clip(MaterialTheme.shapes.small).background(Color.Black.copy(alpha = .55f))
        .padding(horizontal = 8.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f, fill = false), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall)
        detail?.let { Text(" · $it", color = Color.White.copy(alpha = .75f), maxLines = 1, style = MaterialTheme.typography.labelSmall) }
    }
}

internal fun editPanelMaxHeight(width: Dp, height: Dp, photoAspect: Float? = null): Dp {
    val preview = minOf(height * 0.45f, photoAspect?.let { width * it } ?: height).coerceAtLeast(height * 0.3f)
    return height - preview
}

@Composable
private fun PhotoEditPager(index: Int, count: Int, modifier: Modifier, onChange: (Int) -> Unit) {
    if (count < 2) return
    Surface(modifier, shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .94f),
        tonalElevation = 3.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IconButton(enabled = index > 0, onClick = { onChange(index - 1) }) { AppIcon(AppGlyph.BACK, "上一张") }
            Text("${index + 1} / $count", style = MaterialTheme.typography.labelMedium)
            IconButton(enabled = index < count - 1, onClick = { onChange(index + 1) }) { AppIcon(AppGlyph.FORWARD, "下一张") }
        }
    }
}
