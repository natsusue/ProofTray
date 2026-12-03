package org.prooftray.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoSelectionTest {
    @Test fun viewerEditKeepsPreviouslySelectedPhotoEvenWhenRatingNoLongerMatches() {
        assertEquals(setOf("a", "b"), selectionAfterQuery(setOf("a", "b"), setOf("b", "c"), setOf("a", "b", "c"), setOf("a")))
    }

    @Test fun viewerEditNeverSelectsAPhotoOrRestoresADeletedFile() {
        assertEquals(setOf("b"), selectionAfterQuery(setOf("a", "b"), setOf("b"), setOf("b", "c"), setOf("a", "c")))
    }

    @Test fun longPressRangeIncludesVisibleCoversInEitherDirection() {
        fun photo(id: String) = PhotoAsset(id, id, id, MediaFormat.JPEG)
        val groups = listOf(PhotoGroup("stack", listOf(photo("one"), photo("hidden"))), PhotoGroup("b", listOf(photo("two"))),
            PhotoGroup("c", listOf(photo("three"))))
        val catalog = CatalogResult(groups, 4, 0)
        assertEquals(listOf("one", "two", "three"), catalog.tileRange("three", "one"))
        assertEquals(listOf("two", "three"), catalog.tileRange("two", "three"))
        assertEquals(listOf("two"), catalog.tileRange("gone", "two"))
        assertEquals(emptyList<String>(), catalog.tileRange("one", "gone"))
    }

    @Test fun changingFilterUsesTheExistingVisibleSelectionRule() {
        assertEquals(setOf("b"), selectionAfterQuery(setOf("a", "b"), setOf("b"), setOf("a", "b"), emptySet()))
    }
}
