package org.prooftray.app

import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.prooftray.app.camera.CameraState
import org.prooftray.app.domain.CatalogResult
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.FilterSpec
import org.prooftray.app.domain.ImportVisibility
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoBrowserState
import org.prooftray.app.domain.PhotoCollection
import org.prooftray.app.domain.PhotoGroup
import org.prooftray.app.domain.SortOrder
import org.prooftray.app.ui.LibraryUiState

class LibraryBrowserTest {
    // An empty camera page exercises real query delivery without loading the native catalog engine.
    private val ids = setOf("a", "b", "c")
    private val photos = ids.map {
        PhotoAsset(it, it, it, MediaFormat.RAW, downloadState = DownloadState.REMOTE, sourceId = "camera", inImportList = true)
    }
    private val state = MutableStateFlow(LibraryUiState(assets = photos, browser = PhotoBrowserState(collection = PhotoCollection.CAMERA_IMPORT)))
    private val completed = Channel<Unit>(Channel.UNLIMITED)
    private val notices = mutableListOf<String>()

    private fun withBrowser(block: suspend (LibraryBrowser) -> Unit) = runBlocking {
        val browser = LibraryBrowser(this, state, {}, onQueryRunning = { if (!it) completed.trySend(Unit) },
            onError = { error(it) }, onNotice = { notices += it })
        try {
            withTimeout(5000) {
                completed.receive()
                state.value = state.value.copy(selectedIds = ids)
                block(browser)
            }
        } finally { coroutineContext.cancelChildren() }
    }

    @Test fun sortPreservesViewerSelectionAndOnlyTheLastFilterCountsManualChanges() = withBrowser { browser ->
        browser.retainViewerSelection(ids)
        browser.setFilter(FilterSpec(sortOrder = SortOrder.NAME))
        completed.receive()
        assertEquals(ids, state.value.selectedIds)
        browser.setImportVisibility(ImportVisibility.ALL)
        browser.setImportVisibility(ImportVisibility.IMPORTED)
        browser.setFilter(state.value.filter)
        assertEquals(ids, state.value.selectedIds)
        browser.toggleSelection("b")
        completed.receive()
        assertEquals(emptySet<String>(), state.value.selectedIds)
        assertEquals(listOf("已选的 2 张均不符合当前筛选，已取消选择"), notices)
    }

    @Test fun clearingBeforeResultsSuppressesNoticesEvenIfSortSupersedesTheFilterQuery() = withBrowser { browser ->
        browser.setFilter(FilterSpec(minimumRating = 4))
        browser.setFilter(state.value.filter.copy(sortOrder = SortOrder.RATING))
        browser.clearSelection()
        completed.receive()
        assertEquals(emptySet<String>(), state.value.selectedIds)
        assertEquals(emptyList<String>(), notices)
    }

    @Test fun clearingAndPickingAgainBeforeTheResultCountsOnlyTheNewSelection() = withBrowser { browser ->
        val oldGrid = CatalogResult(photos.map { PhotoGroup(it.id, listOf(it)) }, photos.size, 0)
        state.value = state.value.copy(catalog = oldGrid)
        browser.setFilter(FilterSpec(minimumRating = 5))
        browser.clearSelection()
        browser.toggleSelection("c")
        assertEquals(setOf("c"), state.value.selectedIds)
        completed.receive()
        assertEquals(emptySet<String>(), state.value.selectedIds)
        assertEquals(listOf("已选的 1 张均不符合当前筛选，已取消选择"), notices)
    }

    @Test fun finalCameraBatchReconcilesSelectionEvenWhenItsIdsMatchTheLastProgressUpdate() = withBrowser { browser ->
        state.value = state.value.copy(camera = CameraState(connected = true, busy = true, sourceId = "camera"))
        browser.setFilter(FilterSpec(sortOrder = SortOrder.OLDEST))
        completed.receive()
        assertEquals(ids, state.value.selectedIds)
        assertEquals(emptyList<String>(), notices)
        state.value = state.value.copy(camera = state.value.camera.copy(busy = false))
        browser.refresh()
        completed.receive()
        assertEquals(emptySet<String>(), state.value.selectedIds)
        assertEquals(listOf("相机批次已更新，已取消选择 3 张照片"), notices)
    }

    @Test fun changingPagesClearsSelectionAndCancelsAPendingFilterNotice() = withBrowser { browser ->
        browser.setFilter(FilterSpec(minimumRating = 4))
        browser.setCollection(PhotoCollection.CAMERA_IMPORT)
        assertEquals(ids, state.value.selectedIds)
        browser.setCollection(PhotoCollection.LIBRARY)
        assertEquals(emptySet<String>(), state.value.selectedIds)
        completed.receive()
        assertEquals(emptyList<String>(), notices)
    }
}
