package org.prooftray.app.domain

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
