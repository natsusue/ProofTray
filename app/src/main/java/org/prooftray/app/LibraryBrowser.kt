package org.prooftray.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.prooftray.app.domain.BrowserChange
import org.prooftray.app.domain.CatalogResult
import org.prooftray.app.domain.FilterSpec
import org.prooftray.app.domain.ImportVisibility
import org.prooftray.app.domain.LibrarySection
import org.prooftray.app.domain.PhotoBrowserState
import org.prooftray.app.domain.PhotoCollection
import org.prooftray.app.domain.QuerySelection
import org.prooftray.app.domain.SortOrder
import org.prooftray.app.domain.changeTo
import org.prooftray.app.domain.collectionAssets
import org.prooftray.app.domain.selectionForCatalog
import org.prooftray.app.domain.tileRange
import org.prooftray.app.domain.visiblePhotoIds
import org.prooftray.app.ui.LibraryUiState

/** Owns navigation, filtering and selection for the library and camera import lists. */
internal class LibraryBrowser(
    scope: CoroutineScope, private val state: MutableStateFlow<LibraryUiState>, private val setCameraSort: (SortOrder) -> Unit,
    onQueryRunning: (Boolean) -> Unit, onError: (String) -> Unit, private val onNotice: (String) -> Unit
) {
    private var retainedSelection = emptySet<String>()
    private var filterPending = false
    private var waitingForBatch = false
    private val query = CatalogQueryRunner(scope, onQueryRunning, ::applyCatalog) { error ->
        onError(if (error is LinkageError) "C++ 筛选库未能加载，请检查应用的原生库打包：${error.message}"
            else "筛选失败：${error.message ?: "无法读取目录"}")
    }

    fun setCollection(collection: PhotoCollection) = updateBrowser(state.value.browser.copy(collection = collection), changePage = true)

    fun setLibrarySection(section: LibrarySection, sourceId: String?) {
        val current = state.value.browser
        val parent = sourceId.takeIf { section == LibrarySection.EXPORTS }
        updateBrowser(current.copy(collection = PhotoCollection.LIBRARY, librarySection = section, exportSourceId = parent,
            versionsFilter = if (parent == current.exportSourceId) current.versionsFilter else FilterSpec()), changePage = true)
    }

    fun setFilter(filter: FilterSpec) = updateBrowser(state.value.browser.withFilter(filter))
    fun setImportVisibility(visibility: ImportVisibility) = updateBrowser(state.value.browser.copy(importVisibility = visibility))
    fun setOfflinePreviews(visible: Boolean) = updateBrowser(state.value.browser.copy(showOfflinePreviews = visible))

    private fun updateBrowser(next: PhotoBrowserState, changePage: Boolean = false) {
        val previous = state.value.browser
        val change = previous.changeTo(next, changePage)
        when (change) {
            BrowserChange.UNCHANGED -> return
            BrowserChange.PAGE -> {
                retainedSelection = emptySet()
                filterPending = false
                waitingForBatch = false
                state.update { it.copy(browser = next, selectedIds = emptySet(), catalog = CatalogResult(emptyList(), 0, 0)) }
            }
            BrowserChange.SORT -> state.update { it.copy(browser = next) }
            BrowserChange.FILTER -> {
                retainedSelection = emptySet()
                filterPending = true
                state.update { it.copy(browser = next) }
            }
        }
        if (next.collection == PhotoCollection.CAMERA_IMPORT && (changePage || previous.importFilter.sortOrder != next.importFilter.sortOrder)) {
            setCameraSort(next.importFilter.sortOrder)
        }
        // Import visibility and offline availability can change without changing the query's asset list.
        refresh(forceResult = change == BrowserChange.PAGE || change == BrowserChange.FILTER)
    }

    fun setCollapseStacks(enabled: Boolean) {
        state.update { it.copy(collapseStacks = enabled) }
        refresh()
    }

    fun refresh(forceResult: Boolean = false) {
        val current = state.value
        val source = current.camera.sourceId.takeIf { current.camera.connected }
        val members = collectionAssets(current.assets, current.browser, source, current.camera.catalogIds, current.manualImport.variant)
        // The last progress update and the finished batch often have identical IDs.
        val finishBatch = waitingForBatch && !current.camera.readingCatalog
        query.submit(members, current.filter, current.collapseStacks, forceResult || finishBatch)
    }

    private fun applyCatalog(catalog: CatalogResult) {
        val visible = catalog.visiblePhotoIds()
        lateinit var selection: QuerySelection
        state.update { current ->
            val camera = current.camera.takeIf { current.browser.collection == PhotoCollection.CAMERA_IMPORT && it.connected }
            val available = current.assets.mapTo(hashSetOf()) { it.id }
            selection = selectionForCatalog(current.selectedIds, visible, available, retainedSelection, filterPending,
                camera?.catalogIds, camera?.readingCatalog == true)
            current.copy(catalog = catalog, selectedIds = selection.ids)
        }
        waitingForBatch = selection.deferred
        if (!waitingForBatch) filterPending = false
        selection.notice?.let(onNotice)
    }

    fun toggleSelection(id: String) {
        val current = state.value
        if (id !in current.selectedIds && current.catalog.groups.none { group -> group.members.any { it.id == id } }) return
        retainedSelection -= id
        state.update { it.copy(selectedIds = if (id in it.selectedIds) it.selectedIds - id else it.selectedIds + id) }
    }

    fun selectRange(anchor: String, end: String): Int {
        var added = 0
        state.update { current ->
            val selected = current.selectedIds + current.catalog.tileRange(anchor, end)
            added = selected.size - current.selectedIds.size
            current.copy(selectedIds = selected)
        }
        return added
    }

    fun selectVisible() {
        retainedSelection = emptySet()
        state.update { it.copy(selectedIds = it.catalog.visiblePhotoIds()) }
    }

    fun clearSelection() {
        retainedSelection = emptySet()
        state.update { it.copy(selectedIds = emptySet()) }
    }

    fun deselect(ids: Set<String>) {
        retainedSelection -= ids
        state.update { it.copy(selectedIds = it.selectedIds - ids) }
    }

    fun retainViewerSelection(ids: Set<String>) {
        retainedSelection += ids.intersect(state.value.selectedIds)
    }
}
