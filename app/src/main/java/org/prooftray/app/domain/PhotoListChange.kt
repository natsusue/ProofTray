package org.prooftray.app.domain

/** Retain only edited fields. Undo applies to the latest record and skips fields that have since changed. */
internal class PhotoListChange private constructor(
    private val rating: ValueChange<Int>?, private val pick: ValueChange<PickState>?, private val tags: ValueChange<Set<String>>?,
    private val hidden: ValueChange<Boolean>?, private val inImportList: ValueChange<Boolean>?
) {
    constructor(before: PhotoAsset, after: PhotoAsset) : this(
        difference(before.rating, after.rating), difference(before.pickState, after.pickState), difference(before.tags, after.tags),
        difference(before.hiddenFromLibrary, after.hiddenFromLibrary), difference(before.inImportList, after.inImportList)
    )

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

    companion object {
        private fun <T> difference(before: T, after: T) = if (before == after) null else ValueChange(before, after)

        // The camera process returns only IDs whose import-list flag changed. No photo metadata crosses for undo.
        fun removedFromImport() = PhotoListChange(null, null, null, null, ValueChange(true, false))
    }
}
