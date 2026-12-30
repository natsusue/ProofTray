package org.prooftray.app.domain

internal enum class BrowserChange { UNCHANGED, PAGE, SORT, FILTER }

internal fun PhotoBrowserState.changeTo(next: PhotoBrowserState, changePage: Boolean): BrowserChange = when {
    this == next -> BrowserChange.UNCHANGED
    changePage -> BrowserChange.PAGE
    withFilter(filter.copy(sortOrder = next.filter.sortOrder)) == next -> BrowserChange.SORT
    else -> BrowserChange.FILTER
}

internal fun CatalogResult.visiblePhotoIds(): Set<String> = buildSet {
    for (group in groups) group.members.mapTo(this) { it.id }
}

internal fun CatalogResult.selectedPhotos(ids: Set<String>): List<PhotoAsset> =
    groups.asSequence().flatMap { it.members }.filter { it.id in ids }.distinctBy { it.id }.toList()

/** Range selection follows visible tiles in the current sort, including both endpoints. */
internal fun CatalogResult.tileRange(anchor: String, end: String): List<String> {
    val ids = groups.map { it.members.first().id }
    val first = ids.indexOf(anchor)
    val last = ids.indexOf(end)
    if (last < 0) return emptyList()
    if (first < 0) return listOf(end)
    return ids.subList(minOf(first, last), maxOf(first, last) + 1)
}

/** Viewer actions may move the current photo outside a filter, but must not silently change the existing multi-selection. */
internal fun selectionAfterQuery(selected: Set<String>, visible: Set<String>, available: Set<String>, retained: Set<String>): Set<String> =
    selected.filterTo(linkedSetOf()) { it in available && (it in visible || it in retained) }

internal data class QuerySelection(val ids: Set<String>, val notice: String? = null, val deferred: Boolean = false)

/** Use the live selection when the query completes, including any changes made while the old grid was visible. */
internal fun selectionForCatalog(
    selected: Set<String>, visible: Set<String>, available: Set<String>, retained: Set<String>, filterChanged: Boolean,
    cameraBatch: Set<String>? = null, readingCatalog: Boolean = false
): QuerySelection {
    // A viewer edit may hide a match, but cannot keep a photo from an obsolete camera batch available for import.
    val retainedHere = if (cameraBatch == null) retained else retained.intersect(cameraBatch)
    val after = selectionAfterQuery(selected, visible, available, retainedHere)
    val removed = selected.size - after.size
    if (removed == 0) return QuerySelection(after)
    // A fresh traversal publishes an empty set, then progressively larger subsets of the same batch.
    if (cameraBatch != null && readingCatalog) return QuerySelection(selected.intersect(available), deferred = true)
    val notice = when {
        filterChanged && after.isEmpty() -> "已选的 $removed 张均不符合当前筛选，已取消选择"
        filterChanged -> "筛选后保留 ${after.size} 张已选照片，移出 $removed 张"
        cameraBatch != null && selected.any { it in available && it !in after && it !in cameraBatch } -> {
            if (after.isEmpty()) "相机批次已更新，已取消选择 $removed 张照片"
            else "相机批次更新后保留 ${after.size} 张已选照片，移出 $removed 张"
        }
        else -> null
    }
    return QuerySelection(after, notice)
}
