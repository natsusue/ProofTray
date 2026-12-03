package org.prooftray.app.domain

/** Retain only edited fields. Undo applies to the latest record and skips fields that have since changed. */
internal class PhotoListChange(before: PhotoAsset, after: PhotoAsset) {
    private val rating = difference(before.rating, after.rating)
    private val pick = difference(before.pickState, after.pickState)
    private val tags = difference(before.tags, after.tags)
    private val hidden = difference(before.hiddenFromLibrary, after.hiddenFromLibrary)
    private val inImportList = difference(before.inImportList, after.inImportList)

    fun restore(photo: PhotoAsset): PhotoAsset? {
        val restored = photo.copy(
            rating = rating?.restore(photo.rating) ?: photo.rating, pickState = pick?.restore(photo.pickState) ?: photo.pickState,
            tags = tags?.restore(photo.tags) ?: photo.tags, hiddenFromLibrary = hidden?.restore(photo.hiddenFromLibrary) ?: photo.hiddenFromLibrary,
            inImportList = inImportList?.restore(photo.inImportList) ?: photo.inImportList)
        return restored.takeIf { it != photo }
    }

    fun overlapsViewerMark(newer: PhotoListChange): Boolean = (rating != null && newer.rating != null) || (pick != null && newer.pick != null)

    private class ValueChange<T>(val before: T, val after: T) {
        fun restore(current: T): T = if (current == after) before else current
    }

    private fun <T> difference(before: T, after: T) = if (before == after) null else ValueChange(before, after)
}
