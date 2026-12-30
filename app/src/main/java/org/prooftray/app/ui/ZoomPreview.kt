package org.prooftray.app.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.prooftray.app.data.PhotoDetailSource
import org.prooftray.app.data.PhotoPreviewLoader
import org.prooftray.app.data.PreviewOrigin
import org.prooftray.app.domain.DetailViewport
import org.prooftray.app.domain.DetailWindow
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoFrame
import org.prooftray.app.domain.PixelArea
import org.prooftray.app.domain.PreviewDimensions
import org.prooftray.app.domain.PreviewTransform

internal val LocalOriginalPreview = staticCompositionLocalOf<(suspend (PhotoAsset, Int, suspend (String) -> Unit) -> Unit)?> { null }
internal val LocalPreviewSource = staticCompositionLocalOf<String?> { null }
private val detailDispatcher = Dispatchers.IO.limitedParallelism(2)
private data class DetailPatch(val bitmap: Bitmap, val size: PreviewDimensions, val window: DetailWindow? = null)
private data class DetailState(val patch: DetailPatch? = null, val hint: String? = null, val loading: Boolean = false)

@Composable
internal fun ZoomPreview(
    asset: PhotoAsset, transform: PreviewTransform, maxEdge: Int, active: Boolean = true, panels: Int = 1,
    onTap: (() -> Unit)? = null, onSwipeDown: (() -> Unit)? = null, onPull: ((Float?) -> Unit)? = null,
    displacement: () -> Float = { 0f }, onTransform: (PreviewTransform) -> Unit
) = key(asset.id) {
    val preview = rememberPhotoPreview(asset, maxEdge, requestCamera = active)
    var bounds by remember { mutableStateOf(IntSize.Zero) }
    val viewport = DetailViewport(bounds.width, bounds.height, transform)
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = active && lifecycle == Lifecycle.State.RESUMED && bounds.width > 0 && bounds.height > 0
    val detail = rememberDetail(asset, viewport, preview, visible, panels)
    val base = preview.image?.bitmap
    val dimensions = detail.patch?.size ?: base?.let { PreviewDimensions(it.width, it.height) }
    val current by rememberUpdatedState(dimensions?.let(viewport::constrained) ?: transform)
    val update by rememberUpdatedState(onTransform)
    val tap by rememberUpdatedState(onTap)
    val dismiss by rememberUpdatedState(onSwipeDown)
    val pull by rememberUpdatedState(onPull)
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged { bounds = it }
        .photoZoom(asset.id, { current }, { tap?.invoke() }, if (onSwipeDown == null) null else ({ dismiss?.invoke() }),
            { pull?.invoke(it) }) { update(it) }, contentAlignment = Alignment.Center) {
        if (dimensions == null) PreviewPlaceholder(asset, preview.loading)
        else Canvas(Modifier.fillMaxSize().semantics { contentDescription = asset.name }) {
            if (viewport.width <= 0 || viewport.height <= 0) return@Canvas
            val frame = viewport.frame(dimensions)
            val patch = detail.patch
            translate(top = displacement()) {
                if (base != null && (patch == null || patch.window?.area?.contains(viewport.visible(frame)) == false)) {
                    drawPhoto(base, frame)
                }
                if (patch != null) drawPhoto(patch.bitmap, frame, patch.window?.area)
            }
        }
        if (transform.scale == 1f) preview.image?.let { SourceLabel(asset, it) }
        DetailHint(detail, Modifier.align(Alignment.BottomCenter).padding(12.dp))
    }
}

/** Draw the crop directly at display density, independent of the reduced preview's raster size. */
private fun DrawScope.drawPhoto(bitmap: Bitmap, frame: PhotoFrame, area: PixelArea? = null) {
    val left = (frame.left + (area?.left ?: 0) * frame.ratio).roundToInt()
    val top = (frame.top + (area?.top ?: 0) * frame.ratio).roundToInt()
    val right = (if (area == null) frame.right else frame.left + area.right * frame.ratio).roundToInt()
    val bottom = (if (area == null) frame.bottom else frame.top + area.bottom * frame.ratio).roundToInt()
    if (right > left && bottom > top) {
        drawImage(bitmap.asImageBitmap(), dstOffset = IntOffset(left, top), dstSize = IntSize(right - left, bottom - top))
    }
}

@Composable
private fun DetailHint(detail: DetailState, modifier: Modifier) {
    var visible by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    LaunchedEffect(detail.hint) {
        visible = false
        val hint = detail.hint ?: return@LaunchedEffect
        if (detail.loading) delay(400)
        text = hint
        visible = true
        delay(1600)
        visible = false
    }
    AnimatedVisibility(visible, modifier, enter = fadeIn(), exit = fadeOut()) {
        Text(text, Modifier.background(MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.88f), MaterialTheme.shapes.extraLarge)
            .padding(horizontal = 14.dp, vertical = 7.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.inverseOnSurface, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun rememberDetail(
    asset: PhotoAsset, viewport: DetailViewport, preview: PhotoPreviewState, visible: Boolean, panels: Int
): DetailState {
    val context = LocalContext.current.applicationContext
    val inspect by rememberUpdatedState(LocalOriginalPreview.current)
    val current by rememberUpdatedState(viewport)
    val quick by rememberUpdatedState(preview.image)
    val local = asset.downloadState == DownloadState.DOWNLOADED && (asset.format != MediaFormat.RAW || asset.uri != asset.previewUri)
    val generation = if (local) 0 else LocalCameraSessionGeneration.current
    val connected = !local && asset.sourceId == LocalPreviewSource.current
    // A normal camera thumbnail completing in the background must not start a second original read.
    return key(asset.id, asset.sourceId, asset.downloadState, asset.uri.takeIf { local }, asset.sizeBytes, generation, connected, panels) {
        var entered by remember { mutableStateOf(false) }
        var held by remember { mutableStateOf(false) }
        var detail by remember { mutableStateOf(DetailState()) }
        val wanted = visible && viewport.transform.inspect(entered)
        LaunchedEffect(wanted, visible) {
            if (wanted) {
                if (!held) delay(300)
                entered = true
                held = true
            } else {
                entered = false
                // Reuse an already decoded source for a quick second look. Unfinished transfers cancel on zoom-out.
                if (visible && detail.patch != null) delay(6000)
                held = false
            }
        }
        LaunchedEffect(held && visible) {
            if (!held || !visible) {
                detail = DetailState()
                return@LaunchedEffect
            }
            val image = quick
            val nativeSize = image != null && image.origin == PreviewOrigin.ORIGINAL &&
                image.bitmap.width >= image.dimensions.width && image.bitmap.height >= image.dimensions.height
            if (nativeSize || (!local && !connected) || asset.downloadState == DownloadState.QUEUED) {
                detail = DetailState(hint = when {
                    nativeSize -> "已是当前文件的原始分辨率"
                    asset.downloadState == DownloadState.QUEUED -> "原片已在导入队列中"
                    else -> "连接原相机后可查看超清预览"
                })
                return@LaunchedEffect
            }
            detail = DetailState(hint = if (local) "正在加载超清预览" else "正在从相机读取原片", loading = true)
            suspend fun read(uri: String) {
                val input = if (local) asset else asset.copy(uri = uri, previewUri = null)
                loadDetail(context, input, temporary = !local, panels = panels, viewport = { current }, quick = { quick?.bitmap }) { detail = it }
            }
            try {
                if (local) read(asset.uri) else checkNotNull(inspect)(asset, generation, ::read)
            } catch (stop: CancellationException) { throw stop }
            catch (_: OutOfMemoryError) {
                PhotoPreviewLoader.clearMemoryCache()
                detail = DetailState(hint = "内存不足，保留普通预览")
            } catch (_: Exception) {
                detail = DetailState(hint = "超清预览暂不可用")
            }
        }
        if (entered && wanted) detail else DetailState()
    }
}

private suspend fun loadDetail(
    context: Context, input: PhotoAsset, temporary: Boolean, panels: Int, viewport: () -> DetailViewport,
    quick: () -> Bitmap?, display: (DetailState) -> Unit
) = withContext(detailDispatcher) {
    val ready = "已进入超清预览"
    fun showFull(source: PhotoDetailSource) {
        val image = checkNotNull(source.bitmap)
        val base = quick()
        if (base != null && source.size.longestEdge <= maxOf(base.width, base.height)) {
            image.recycle()
            display(DetailState(hint = "已达当前可用分辨率"))
        } else display(DetailState(DetailPatch(image, source.size), ready))
    }
    val source = PhotoDetailSource.open(context, input, temporary, panels)
    source.use {
        ensureActive()
        if (source.bitmap != null) {
            showFull(source)
            return@withContext
        }
        val base = quick()
        if (base != null && source.size.longestEdge <= maxOf(base.width, base.height)) {
            display(DetailState(hint = "已达当前可用分辨率"))
            return@withContext
        }
        val budget = minOf(8_000_000L, Runtime.getRuntime().maxMemory() / 32 / panels)
        var previous: DetailWindow? = null
        try {
            snapshotFlow(viewport).collectLatest { view ->
                if (view.width == 0 || view.height == 0 || !view.transform.inspect(true)) return@collectLatest
                val frame = view.frame(source.size)
                val next = view.window(frame, budget)
                previous?.let { last ->
                    if (last.sample <= next.sample && last.area.contains(view.visible(frame))) return@collectLatest
                    delay(55)
                }
                val tile = source.read(next)
                if (!currentCoroutineContext().isActive) {
                    tile.recycle()
                    return@collectLatest
                }
                previous = next
                display(DetailState(DetailPatch(tile, source.size, next), ready))
            }
        } catch (stop: CancellationException) { throw stop }
        catch (_: Exception) {
            // A provider can accept the image header but fail a region read. Try the app's normal full-image path once.
            ensureActive()
            val full = PhotoDetailSource.fallback(context, input, panels)
            ensureActive()
            showFull(full)
        }
    }
}
