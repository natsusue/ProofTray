package org.prooftray.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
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
import org.prooftray.app.domain.editSessionScopeNotice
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
    val targetIds = remember(assets) { assets.mapTo(linkedSetOf()) { it.id } }
    val scopeNotice = remember(targetIds, session.sessionPhotoIds, session.inheritedEffects) {
        editSessionScopeNotice(targetIds, session.sessionPhotoIds, session.inheritedEffects)
    }
    val draftLook by session.look
    val draftFrame by session.frame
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
    var gestureNotice by remember(session, tab, asset.uri, reload) { mutableStateOf<String?>(null) }
    fun holdScopeNotice(active: Boolean) {
        gestureNotice = if (active) gestureNotice ?: scopeNotice else null
    }
    var metadataOverride by remember(asset.uri, reload) { mutableStateOf<Map<String, String>?>(null) }
    val frameState by session.frameState
    val editor = frameState.getOrNull()
    var seenDeletions by session.seenDeletions
    LaunchedEffect(state.deletedFrameTemplateIds) {
        val deleted = state.deletedFrameTemplateIds - seenDeletions
        if (draftFrame?.id in deleted) session.clearFrame()
        seenDeletions = state.deletedFrameTemplateIds
    }
    LaunchedEffect(session, state.luts, state.removedLuts, allowLog) {
        session.sanitizeColorHistory(allowLog)
        if ((!allowLog && draftLook.usesLog) ||
            (draftLook.lutId != null && (state.luts + state.removedLuts).none { it.id == draftLook.lutId })) {
            session.changeLook(draftLook.withoutLut(), userEdit = false); draftLookKey = null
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
        actions.onCommitEdit(committed.look ?: ColorLookSettings(), committed.frame, targetIds)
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
            onClearFrame = session::clearFrame, extraMenu = extra)
        (gestureNotice ?: scopeNotice)?.let { notice ->
            EditScopeBanner(notice, "清除沿用", enabled = gestureNotice == null && editor?.busy != true, onClick = session::clearInheritedEffects)
        }
    }
    val pager: @Composable BoxScope.() -> Unit = {
        PhotoEditPager(currentIndex, assets.size, Modifier) { next ->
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
                            onGesture = { active ->
                                holdScopeNotice(active)
                                if (active) session.beginColorGesture() else session.endColorGesture()
                            },
                            onReady = { ready = it }, onRetry = { reload++; ready = false }, header = header, pager = pager)
                        else if (editor != null) FrameEditorScreen(asset, graded, metadataOverride ?: sources.values, editor, state, actions,
                            operationScope = frameScope, snackbar = frameSnackbar,
                            onMetadataChanged = { metadataOverride = it },
                            onReady = { ready = it && graded.renderedLook == draftLook }, onRetry = { reload++; ready = false },
                            header = header, pager = pager, onGesture = ::holdScopeNotice)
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
    if (exporting) ExportDialog(assets, draftLook, draftFrame, state, actions, sessionPhotoIds = session.sessionPhotoIds,
        inheritedEffects = session.inheritedEffects,
        onChange = { target, choices -> exportDraft = choices; exporting = false; switchTo(target) }, onExport = { options, directory ->
            commit(); actions.onExportPhotos(targetIds, options, directory); onDismiss()
        }, onDismiss = { exporting = false; exportDraft = null }, initial = exportDraft)
    if (confirmingClose) AlertDialog(onDismissRequest = ::cancelClose, title = { Text("保留修改？") },
        text = { Text("保留后，调色和边框将用于成片导出，也可能沿用到后续照片。可随时清除。") }, confirmButton = {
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

internal fun useSideBySideEditLayout(maxWidth: Dp, maxHeight: Dp): Boolean =
    maxWidth >= 700.dp || (maxWidth > maxHeight && maxWidth >= 480.dp)

internal fun editToolDeckHeight(maxHeight: Dp): Dp =
    (maxHeight * 0.45f).coerceIn(248.dp, 372.dp).coerceAtMost((maxHeight - 180.dp).coerceAtLeast(160.dp))

/** Reserve the same strip below both canvases so changing tools never moves the photo. */
@Composable
internal fun EditPreviewStage(modifier: Modifier, label: String, canvasModifier: Modifier = Modifier,
    actions: @Composable () -> Unit = {}, content: @Composable BoxScope.() -> Unit) {
    Column(modifier.background(PhotoCanvasDarkSurface)) {
        Box(Modifier.fillMaxWidth().weight(1f).then(canvasModifier), contentAlignment = Alignment.Center, content = content)
        Column(Modifier.fillMaxWidth().height(40.dp).background(PhotoCanvasSurfaceElevated)) {
            HorizontalDivider(thickness = 1.dp, color = PhotoCanvasHairline)
            Row(Modifier.fillMaxSize().padding(start = 12.dp, end = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f).padding(end = 4.dp), color = PhotoCanvasMutedContent, maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.labelSmall)
                actions()
            }
        }
    }
}

@Composable
private fun PhotoEditPager(index: Int, count: Int, modifier: Modifier, onChange: (Int) -> Unit) {
    if (count < 2) return
    val colors = IconButtonDefaults.iconButtonColors(contentColor = PhotoCanvasContent,
        disabledContentColor = PhotoCanvasMutedContent.copy(alpha = 0.45f))
    Surface(modifier, shape = MaterialTheme.shapes.extraLarge, color = PhotoCanvasSurfaceElevated, contentColor = PhotoCanvasContent,
        border = BorderStroke(1.dp, PhotoCanvasHairline), tonalElevation = 0.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            IconButton(enabled = index > 0, onClick = { onChange(index - 1) }, colors = colors) { AppIcon(AppGlyph.BACK, "上一张") }
            Text("${index + 1} / $count", style = MaterialTheme.typography.labelMedium)
            IconButton(enabled = index < count - 1, onClick = { onChange(index + 1) }, colors = colors) { AppIcon(AppGlyph.FORWARD, "下一张") }
        }
    }
}
