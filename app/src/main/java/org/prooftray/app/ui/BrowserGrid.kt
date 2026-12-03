package org.prooftray.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt
import org.prooftray.app.domain.PhotoGroup

internal data class BrowserGridItem(val group: PhotoGroup?, val groupIndex: Int, val day: String, val key: String)

internal fun browserGridItems(groups: List<PhotoGroup>, dates: Boolean, zone: ZoneId): List<BrowserGridItem> = buildList {
    var previous: String? = null
    groups.forEachIndexed { index, group ->
        val day = group.members.first().capturedAtMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() } ?: "拍摄日期未知"
        if (dates && day != previous) add(BrowserGridItem(null, index, day, "day:${group.id}"))
        add(BrowserGridItem(group, index, day, "tile:${group.id}"))
        previous = day
    }
}

internal fun LazyGridState.hasVisibleAnchor(entries: List<BrowserGridItem>, photoId: String): Boolean {
    val layout = layoutInfo
    return layout.visibleItemsInfo.any { item ->
        val entry = entries.getOrNull(item.index)
        entry != null && entry.key == item.key && entry.group?.members?.firstOrNull()?.id == photoId &&
            item.offset.y < layout.viewportEndOffset && item.offset.y + item.size.height > layout.viewportStartOffset
    }
}

@Composable
internal fun BrowserGrid(
    entries: List<BrowserGridItem>, grid: LazyGridState, footer: (@Composable () -> Unit)?, tile: @Composable (PhotoGroup) -> Unit
) {
    var requestedColumns by rememberSaveable { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val maximum = (maxWidth.value / 60f).toInt().coerceIn(1, 12)
        val columns = (requestedColumns.takeIf { it > 0 } ?: ((maxWidth.value + 4f) / 116f).toInt()).coerceIn(1, maximum)
        val latestColumns by rememberUpdatedState(columns)
        val rail = entries.size > columns * 8
        LazyVerticalGrid(columns = GridCells.Fixed(columns), state = grid,
            contentPadding = PaddingValues(start = 4.dp, top = 4.dp, bottom = 4.dp, end = if (rail) 34.dp else 4.dp),
            modifier = Modifier.fillMaxSize().pointerInput(grid, maximum) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var zoom = 1f
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } >= 2) {
                            zoom *= event.calculateZoom()
                            val current = latestColumns
                            val next = when { zoom >= 1.3f -> current - 1; zoom <= 1f / 1.3f -> current + 1; else -> current }.coerceIn(1, maximum)
                            if (next != current) {
                                grid.requestScrollToItem(grid.firstVisibleItemIndex)
                                requestedColumns = next
                                zoom = 1f
                            }
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }, horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(entries, key = { it.key }, contentType = { if (it.group == null) "date" else "photo" },
                span = { GridItemSpan(if (it.group == null) maxLineSpan else 1) }) { item ->
                if (item.group == null) Text(item.day, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelLarge)
                else tile(item.group)
            }
            if (footer != null) item(key = "catalog-load-more", span = { GridItemSpan(maxLineSpan) }) { footer() }
        }
        if (rail) GridScrollRail(grid, entries, Modifier.align(Alignment.CenterEnd))
    }
}

@Composable
private fun GridScrollRail(grid: LazyGridState, entries: List<BrowserGridItem>, modifier: Modifier) {
    var dragging by remember { mutableStateOf(false) }
    val maxFirst by remember(grid) { derivedStateOf {
        val layout = grid.layoutInfo
        (layout.totalItemsCount - layout.visibleItemsInfo.size).coerceAtLeast(1)
    } }
    val fraction by remember(grid) { derivedStateOf { (grid.firstVisibleItemIndex.toFloat() / maxFirst).coerceIn(0f, 1f) } }
    val currentDay by remember(grid, entries) { derivedStateOf { entries[grid.firstVisibleItemIndex.coerceIn(entries.indices)].day } }
    fun jump(value: Float) { grid.requestScrollToItem((value.coerceIn(0f, 1f) * maxFirst).roundToInt()) }
    Box(modifier.fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
        if (dragging) Surface(Modifier.padding(end = 34.dp), color = MaterialTheme.colorScheme.inverseSurface, shape = MaterialTheme.shapes.small) {
            Text(currentDay, Modifier.padding(8.dp), style = MaterialTheme.typography.labelMedium)
        }
        BoxWithConstraints(Modifier.width(32.dp).fillMaxHeight().semantics {
            contentDescription = "快速滚动照片"
            stateDescription = currentDay
            progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
            setProgress { jump(it); true }
        }.pointerInput(grid, entries.size) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                dragging = true
                try {
                    jump(down.position.y / size.height.coerceAtLeast(1))
                    do {
                        val pointer = awaitPointerEvent().changes.first()
                        jump(pointer.position.y / size.height.coerceAtLeast(1))
                        pointer.consume()
                    } while (pointer.pressed)
                } finally { dragging = false }
            }
        }, contentAlignment = Alignment.TopCenter) {
            Box(Modifier.width(2.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceVariant))
            val thumb = minOf(40.dp, maxHeight)
            val travel = maxHeight - thumb
            Box(Modifier.offset { IntOffset(0, (travel.toPx() * fraction).roundToInt()) }.width(8.dp).height(thumb)
                .background(MaterialTheme.colorScheme.primary, MaterialTheme.shapes.small))
        }
    }
}
