package org.prooftray.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.isActive
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoEditTab
import org.prooftray.app.domain.PickState
import org.prooftray.app.domain.PreviewTransform

private fun dismissDistance(heightPx: Float, limitPx: Float) = minOf(heightPx * 0.25f, limitPx).coerceAtLeast(1f)

/** Pinch always zooms; one-finger drags only pan when zoomed, so an enclosing pager keeps its swipe at 1×. */
internal fun Modifier.photoZoom(
    key: Any, current: () -> PreviewTransform, onTap: (() -> Unit)? = null, onSwipeDown: (() -> Unit)? = null,
    onPull: ((Float?) -> Unit)? = null, onTransform: (PreviewTransform) -> Unit
): Modifier = this
    .pointerInput(key) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var dismissible = onSwipeDown != null && current().scale == 1f
            val velocityTracker = if (dismissible) VelocityTracker() else null
            velocityTracker?.addPosition(down.uptimeMillis, down.position)
            var vertical = false
            var distance = 0f
            try {
                do {
                    val event = awaitPointerEvent()
                    val old = current()
                    val multi = event.changes.count { it.pressed } > 1
                    val finger = event.changes.first()
                    val delta = finger.position - down.position
                    if (dismissible) velocityTracker?.addPosition(finger.uptimeMillis, finger.position)
                    if (multi || old.scale > 1f || (!finger.pressed && finger.isConsumed)) {
                        dismissible = false
                        if (vertical) { onPull?.invoke(null); vertical = false }
                    } else if (dismissible && !vertical && delta.getDistance() > viewConfiguration.touchSlop) {
                        vertical = delta.y > kotlin.math.abs(delta.x)
                        dismissible = vertical
                    }
                    if (vertical) {
                        distance = delta.y.coerceAtLeast(0f)
                        onPull?.invoke(distance)
                        finger.consume()
                    }
                    if ((multi || old.scale > 1f) && size.width > 0 && size.height > 0) {
                        val centroid = event.calculateCentroid(useCurrent = false)
                        val focus = if (centroid == Offset.Unspecified) Offset(size.width / 2f, size.height / 2f) else centroid
                        val pan = event.calculatePan()
                        onTransform(old.zoomed(event.calculateZoom(), focus.x / size.width - 0.5f, focus.y / size.height - 0.5f,
                            pan.x / size.width, pan.y / size.height))
                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                } while (event.changes.any { it.pressed })
                if (vertical && current().scale == 1f && velocityTracker != null) {
                    val fastPull = distance >= 36.dp.toPx() && velocityTracker.calculateVelocity().y >= 900.dp.toPx()
                    if (distance >= dismissDistance(size.height.toFloat(), 100.dp.toPx()) || fastPull) onSwipeDown?.invoke()
                }
            } finally { if (vertical) onPull?.invoke(null) }
        }
    }
    .pointerInput(key) {
        detectTapGestures(onTap = { onTap?.invoke() }, onDoubleTap = { offset ->
            val old = current()
            onTransform(if (old.scale > 1f) PreviewTransform()
                else old.zoomed(2.5f, offset.x / size.width - 0.5f, offset.y / size.height - 0.5f))
        })
    }

/** Single-photo viewer: swipe between [assets], pick photos and jump to compare or color without returning to the grid. */
@Composable
fun PhotoViewer(
    assets: List<PhotoAsset>, startId: String, state: LibraryUiState, actions: LibraryActions,
    showNotices: Boolean, onNoticeAction: (UiNotice) -> Unit,
    detailOf: (PhotoAsset) -> String, importing: Boolean, canImport: (PhotoAsset) -> Boolean,
    onExport: (PhotoAsset) -> Unit, onImport: (PhotoAsset) -> Unit, onCamera: () -> Unit, onCompare: (() -> Unit)?,
    canEdit: (PhotoAsset) -> Boolean, onEdit: (PhotoAsset) -> Unit, onFrame: (PhotoAsset) -> Unit,
    versionCount: (PhotoAsset) -> Int, onShowVersions: (PhotoAsset) -> Unit, onPromote: ((PhotoAsset) -> Unit)?,
    onExpandGroup: ((String) -> Unit)? = null,
    onViewInLibrary: ((PhotoAsset) -> Unit)? = null, onViewTasks: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    // The camera catalog can change while the dialog is open. Update page count and content in the same composition.
    val pager = rememberPagerState(initialPage = assets.indexOfFirst { it.id == startId }.coerceAtLeast(0)) { assets.size }
    var zoomed by remember(pager.currentPage) { mutableStateOf(false) }
    var controls by rememberSaveable { mutableStateOf(true) }
    var info by rememberSaveable { mutableStateOf(false) }
    val viewerScope = rememberCoroutineScope()
    val advanceEnabled by rememberUpdatedState(state.settings.viewerAutoAdvance)
    val currentAssets by rememberUpdatedState(assets)
    fun advance(photo: PhotoAsset) {
        val page = pager.currentPage
        if (viewerScope.isActive && advanceEnabled && !pager.isScrollInProgress && currentAssets.getOrNull(page)?.id == photo.id &&
            page < currentAssets.lastIndex) pager.requestScrollToPage(page + 1)
    }
    NoticeSurface(state, actions, showNotices, onNoticeAction) {
        Column(Modifier.fillMaxSize()) {
            LibraryErrorNotice(state, actions)
            val current = assets.getOrNull(pager.currentPage)
            if (controls) Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) { AppIcon(AppGlyph.CLOSE, "关闭") }
                Column(Modifier.weight(1f)) {
                    Text(current?.name.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    if (assets.size > 1) Text("${pager.currentPage + 1} / ${assets.size}", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (current != null) {
                    if (onExpandGroup != null) {
                        val group = remember(state.catalog, current.id) {
                            state.catalog.groups.find { it.members.size > 1 && it.members.first().id == current.id }
                        }
                        if (group != null) TextButton(onClick = { onExpandGroup(group.id) }) { Text("分组 · ${group.members.size} 张") }
                    }
                    val picked = current.id in state.selectedIds
                    IconButton(onClick = { actions.onToggleSelection(current.id) },
                        modifier = Modifier.semantics { contentDescription = if (picked) "取消选择" else "选择" }) {
                        SelectionMark(picked)
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = !zoomed,
                    key = { page -> assets.getOrNull(page)?.id ?: page }) { page ->
                    val asset = assets.getOrNull(page) ?: return@HorizontalPager
                    ZoomablePhoto(asset, page == pager.currentPage, controls, { controls = !controls }, onDismiss) { zoomed = it }
                }
            }
            if (info && current != null) {
                LaunchedEffect(current.id, current.uri, current.downloadState, current.previewRevision) { actions.onReadPhotoMetadata(current) }
                PhotoInfoSheet(current) { info = false }
            }
            if (controls && current != null) {
                if (!importing) EditSessionBar(state, actions, canEdit(current), setOf(current.id)) { tab ->
                    when (tab) {
                        PhotoEditTab.COLOR -> onEdit(current)
                        PhotoEditTab.FRAME -> onFrame(current)
                    }
                }
                val hasVisibleLibraryPhoto = importing && state.manualImport.variant == DownloadVariant.ORIGINAL && remember(state.assets, current) {
                    visibleLibraryPhotoId(state.assets, current) != null
                }
                ViewerActions(current, detailOf(current), state.selectedIds.size, importing, canImport(current), canEdit(current),
                    { photo, rating -> actions.onRatePhoto(photo.id, rating) { if (rating > 0) advance(photo) } },
                    { photo, pick -> actions.onPickPhoto(photo.id, pick) { if (pick != PickState.UNMARKED) advance(photo) } },
                    onExport, onImport, onCamera, onEdit, onFrame, onCompare, versionCount(current), onShowVersions, onPromote,
                    state.manualImport.variant, state.camera.connected, hasVisibleLibraryPhoto, onViewInLibrary, onViewTasks,
                    state.settings.viewerAutoAdvance, actions.onViewerAutoAdvance, onInfo = { info = true })
            }
        }
    }
}

internal enum class ViewerImportActionKind { IMPORT_RAW, IMPORT_ORIGINAL, IMPORT_8MP, IMPORT_2MP, VIEW_LIBRARY, VIEW_TASKS, CONNECT_CAMERA }

internal fun viewerImportAction(
    photo: PhotoAsset, hasVisibleLibraryPhoto: Boolean, variant: DownloadVariant, connected: Boolean, canImport: Boolean,
    hasLibraryJump: Boolean, hasTasksJump: Boolean
): Pair<ViewerImportActionKind, String> {
    if (photo.downloadState == DownloadState.QUEUED && hasTasksJump) return ViewerImportActionKind.VIEW_TASKS to "查看任务"
    if (variant == DownloadVariant.ORIGINAL && hasVisibleLibraryPhoto && hasLibraryJump) {
        return ViewerImportActionKind.VIEW_LIBRARY to "在图库查看"
    }
    if (!canImport && !connected) return ViewerImportActionKind.CONNECT_CAMERA to "连接相机"
    return when (variant) {
        DownloadVariant.CAMERA_JPEG_8MP -> ViewerImportActionKind.IMPORT_8MP to "导入 8MP 副本"
        DownloadVariant.CAMERA_JPEG -> ViewerImportActionKind.IMPORT_2MP to "导入 2MP 副本"
        DownloadVariant.ORIGINAL -> if (photo.format == MediaFormat.RAW) ViewerImportActionKind.IMPORT_RAW to "导入 RAW"
            else ViewerImportActionKind.IMPORT_ORIGINAL to "导入原片"
    }
}

/** Rating and pick state take one tap each while culling; the primary action stays visible and the rest sits behind one menu. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ViewerActions(
    photo: PhotoAsset, detail: String, selectedCount: Int, importing: Boolean, canImport: Boolean, canEdit: Boolean,
    onRate: (PhotoAsset, Int) -> Unit, onPick: (PhotoAsset, PickState) -> Unit,
    onExport: (PhotoAsset) -> Unit, onImport: (PhotoAsset) -> Unit, onCamera: () -> Unit,
    onEdit: (PhotoAsset) -> Unit, onFrame: (PhotoAsset) -> Unit, onCompare: (() -> Unit)?,
    versions: Int, onShowVersions: (PhotoAsset) -> Unit, onPromote: ((PhotoAsset) -> Unit)?,
    variant: DownloadVariant, connected: Boolean, hasVisibleLibraryPhoto: Boolean,
    onViewInLibrary: ((PhotoAsset) -> Unit)?, onViewTasks: (() -> Unit)?,
    autoAdvance: Boolean, onAutoAdvance: (Boolean) -> Unit, onInfo: () -> Unit
) {
    var more by remember(photo.id) { mutableStateOf(false) }
    val canCompare = onCompare != null && selectedCount in 2..4
    val canPromote = onPromote != null && photo.derivedFromId != null
    FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(detail, Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        RatingStars(photo.rating) { onRate(photo, it) }
    }
    FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(PickState.PICKED to "入选", PickState.REJECTED to "排除").forEach { (pick, label) ->
                FilterChip(selected = photo.pickState == pick, label = { Text(label) },
                    onClick = { onPick(photo, if (photo.pickState == pick) PickState.UNMARKED else pick) })
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (importing) {
                val (kind, label) = viewerImportAction(photo, hasVisibleLibraryPhoto, variant, connected, canImport,
                    hasLibraryJump = onViewInLibrary != null, hasTasksJump = onViewTasks != null)
                FilledTonalButton(onClick = {
                    when (kind) {
                        ViewerImportActionKind.VIEW_TASKS -> onViewTasks?.invoke()
                        ViewerImportActionKind.VIEW_LIBRARY -> onViewInLibrary?.invoke(photo)
                        ViewerImportActionKind.CONNECT_CAMERA -> onCamera()
                        else -> onImport(photo)
                    }
                }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text(label) }
            } else {
                if (canEdit) {
                    FilledTonalButton(onClick = { onEdit(photo) }, contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            AppIcon(AppGlyph.TUNE, modifier = Modifier.size(16.dp))
                            Text("编辑", maxLines = 1)
                        }
                    }
                }
                Button(onClick = { onExport(photo) }, contentPadding = PaddingValues(horizontal = 12.dp)) {
                    Text("导出", maxLines = 1)
                }
            }
            Box {
                IconButton(onClick = { more = true }) { AppIcon(AppGlyph.MORE, "照片操作") }
                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    DropdownMenuItem(text = { Text("照片信息") }, onClick = { more = false; onInfo() })
                    DropdownMenuItem(text = { Text("评分或标记后自动下一张") }, trailingIcon = { Checkbox(autoAdvance, onCheckedChange = null) },
                        onClick = { more = false; onAutoAdvance(!autoAdvance) })
                    if (canEdit) {
                        DropdownMenuItem(text = { Text("边框") }, onClick = { more = false; onFrame(photo) })
                    }
                    if (canCompare) DropdownMenuItem(text = { Text("比较 $selectedCount 张") }, onClick = { more = false; onCompare?.invoke() })
                    if ((canEdit || canCompare) && (versions > 0 || canPromote)) HorizontalDivider()
                    if (versions > 0) DropdownMenuItem(text = { Text("$versions 个导出版本") },
                        onClick = { more = false; onShowVersions(photo) })
                    if (canPromote) DropdownMenuItem(text = { Text("放入照片") }, onClick = { more = false; onPromote?.invoke(photo) })
                }
            }
        }
    }
}

/** Tapping the current rating clears it, so 0–5 stars stay one tap away without a menu. */
@Composable
private fun RatingStars(rating: Int, onRate: (Int) -> Unit) {
    val haptic = LocalHapticFeedback.current
    Row {
        (1..5).forEach { value ->
            val filled = value <= rating
            IconButton(onClick = { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onRate(if (value == rating) 0 else value) }) {
                AppIcon(if (filled) AppGlyph.STAR_FILLED else AppGlyph.STAR,
                    if (value == rating) "已评 $value 星，清除评分" else "评为 $value 星",
                    tint = if (filled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun zoomLabel(scale: Float, status: ZoomDetailStatus) = String.format(Locale.ROOT, "%.1f× · %s", scale, status.label)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ZoomablePhoto(
    asset: PhotoAsset, active: Boolean, controls: Boolean, onTap: () -> Unit, onDismiss: () -> Unit, onZoomChange: (Boolean) -> Unit
) {
    val tap by rememberUpdatedState(onTap)
    val dismiss by rememberUpdatedState(onDismiss)
    var transform by remember(asset.id) { mutableStateOf(PreviewTransform()) }
    var status by remember(asset.id) { mutableStateOf(ZoomDetailStatus.LOADING) }
    var retryToken by remember(asset.id) { mutableIntStateOf(0) }
    var pull by remember(asset.id) { mutableStateOf<Float?>(null) }
    val rebound by animateFloatAsState(pull ?: 0f, animationSpec = if (pull != null) snap() else spring(), label = "viewer pull")
    val zoomed = transform.scale > 1f
    LaunchedEffect(active, zoomed) { if (active) onZoomChange(zoomed) }
    val backdrop by animateColorAsState(if (controls) PhotoCanvasDarkSurface else PhotoCanvasBackground, label = "viewer backdrop")
    fun displacement() = if (zoomed) 0f else (pull ?: rebound).coerceAtLeast(0f)
    Box(Modifier.fillMaxSize().clipToBounds().drawBehind {
        val progress = (displacement() / dismissDistance(size.height, 100.dp.toPx())).coerceIn(0f, 1f)
        drawRect(backdrop, alpha = 1f - progress)
    }.semantics(mergeDescendants = true) {
        onClick(if (controls) "隐藏照片操作" else "显示照片操作") { tap(); true }
    }) {
        CompositionLocalProvider(LocalContentColor provides PhotoCanvasContent) {
            ZoomPreview(asset, transform, 3072, active = active, onTap = { tap() }, onSwipeDown = { dismiss() },
                onPull = { pull = it }, displacement = ::displacement, onStatusChange = { status = it }, retryToken = retryToken) { transform = it }
        }
        FlowRow(Modifier.align(Alignment.TopEnd).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (zoomed || status == ZoomDetailStatus.LOADING || status == ZoomDetailStatus.FAILED) {
                Row(Modifier.align(Alignment.CenterVertically).background(PhotoCanvasOverlayContainer, MaterialTheme.shapes.extraLarge),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(zoomLabel(transform.scale, status), Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        color = PhotoCanvasContent, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
                    if (status == ZoomDetailStatus.FAILED) {
                        TextButton(onClick = { retryToken++ }, modifier = Modifier.padding(end = 4.dp),
                            border = BorderStroke(1.dp, PhotoCanvasAction.copy(alpha = 0.7f))) {
                            Text("重试", color = PhotoCanvasContent)
                        }
                    }
                }
            }
            if (controls || zoomed) {
                val inspecting = transform.scale >= 3f
                DarkroomHudButton(label = if (inspecting) "1×" else "3× 细节", active = inspecting, glyph = AppGlyph.LOUPE,
                    modifier = Modifier.align(Alignment.CenterVertically).background(PhotoCanvasOverlayContainer, MaterialTheme.shapes.extraLarge),
                    description = if (inspecting) "复位到 1 倍" else "放大到 3 倍检查细节",
                    onClick = { transform = if (inspecting) PreviewTransform() else PreviewTransform(3f) })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CompareDialog(
    assets: List<PhotoAsset>, state: LibraryUiState, actions: LibraryActions, showNotices: Boolean, onNoticeAction: (UiNotice) -> Unit,
    onDismiss: () -> Unit
) {
    var linked by remember { mutableStateOf(true) }
    var shared by remember { mutableStateOf(PreviewTransform()) }
    var individual by remember { mutableStateOf(emptyMap<String, PreviewTransform>()) }
    fun transformFor(asset: PhotoAsset) = if (linked) shared else individual[asset.id] ?: PreviewTransform()
    fun setAll(transform: PreviewTransform) {
        shared = transform
        individual = if (linked) emptyMap() else assets.associate { it.id to transform }
    }
    NoticeSurface(state, actions, showNotices, onNoticeAction) {
        Column(Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LibraryErrorNotice(state, actions)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 400.dp || LocalDensity.current.fontScale >= 1.3f
                FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (stacked) 1 else 2, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onDismiss) { AppIcon(AppGlyph.CLOSE, "关闭比较") }
                        Text("比较 ${assets.size} 张", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text("同步缩放", style = MaterialTheme.typography.labelLarge)
                        Spacer(Modifier.width(8.dp))
                        Switch(checked = linked, onCheckedChange = { value ->
                            if (!value) individual = assets.associate { it.id to shared }
                            else shared = assets.firstOrNull()?.let { individual[it.id] } ?: PreviewTransform()
                            linked = value
                        })
                        val inspecting = assets.all { transformFor(it).scale >= 3f }
                        TextButton(onClick = { setAll(if (inspecting) PreviewTransform() else PreviewTransform(3f)) }) {
                            Text(if (inspecting) "1×" else "3× 细节")
                        }
                        TextButton(onClick = { setAll(PreviewTransform()) }) { Text("复位") }
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val columns = if (assets.size > 2 || maxWidth > 640.dp) 2 else 1
                val rows = assets.chunked(columns)
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    rows.forEach { row ->
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { asset ->
                                ComparePanel(asset, asset.id in state.selectedIds, { actions.onToggleSelection(asset.id) }, transformFor(asset),
                                    assets.size, Modifier.weight(1f)) { next ->
                                    if (linked) shared = next else individual = individual + (asset.id to next)
                                }
                            }
                            if (row.size < columns) Box(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComparePanel(
    asset: PhotoAsset, selected: Boolean, onToggle: () -> Unit, transform: PreviewTransform, panels: Int, modifier: Modifier,
    onTransform: (PreviewTransform) -> Unit
) {
    var status by remember(asset.id) { mutableStateOf(ZoomDetailStatus.LOADING) }
    var retryToken by remember(asset.id) { mutableIntStateOf(0) }
    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(asset.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                val statusColor = when (status) {
                    ZoomDetailStatus.HIGH_RES -> MaterialTheme.colorScheme.primary
                    ZoomDetailStatus.FAILED -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(zoomLabel(transform.scale, status), style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = statusColor)
                if (status == ZoomDetailStatus.FAILED) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("未读到原片", Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelSmall, color = statusColor)
                        TextButton(onClick = { retryToken++ }, contentPadding = PaddingValues(0.dp)) { Text("重试") }
                    }
                }
            }
            IconButton(onClick = onToggle, modifier = Modifier.semantics { contentDescription = if (selected) "取消选择" else "选择" }) {
                SelectionMark(selected)
            }
        }
        Surface(Modifier.weight(1f).fillMaxWidth().clipToBounds(), shape = MaterialTheme.shapes.small,
            color = PhotoCanvasDarkSurface, contentColor = PhotoCanvasContent) {
            ZoomPreview(asset, transform, 2048, panels = panels, onStatusChange = { status = it },
                retryToken = retryToken, onTransform = onTransform)
        }
    }
}
