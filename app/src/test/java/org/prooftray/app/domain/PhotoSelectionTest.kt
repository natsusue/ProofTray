package org.prooftray.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoSelectionTest {
    @Test fun onlyActualNavigationClearsThePage() {
        val browser = PhotoBrowserState()
        assertEquals(BrowserChange.UNCHANGED, browser.changeTo(browser.copy(), changePage = true))
        assertEquals(BrowserChange.UNCHANGED, browser.changeTo(browser.withFilter(browser.filter), changePage = false))
        assertEquals(BrowserChange.PAGE, browser.changeTo(browser.copy(collection = PhotoCollection.CAMERA_IMPORT), changePage = true))
        assertEquals(BrowserChange.PAGE, browser.changeTo(browser.copy(librarySection = LibrarySection.EXPORTS), changePage = true))
    }

    @Test fun onlyChangingTheActiveSortIsASortOnEveryPage() {
        val exports = PhotoBrowserState(librarySection = LibrarySection.EXPORTS)
        val camera = PhotoBrowserState(collection = PhotoCollection.CAMERA_IMPORT)
        for (page in listOf(PhotoBrowserState(), camera, exports, exports.copy(exportSourceId = "a"))) {
            val initial = page.withFilter(FilterSpec(minimumRating = 3))
            val sorted = initial.withFilter(initial.filter.copy(sortOrder = SortOrder.NAME))
            assertEquals(BrowserChange.SORT, initial.changeTo(sorted, changePage = false))
            assertEquals(BrowserChange.FILTER, initial.changeTo(sorted.withFilter(sorted.filter.copy(minimumRating = 2)), changePage = false))
        }
        val sorted = camera.withFilter(FilterSpec(sortOrder = SortOrder.OLDEST))
        assertEquals(BrowserChange.FILTER, camera.changeTo(sorted.copy(importVisibility = ImportVisibility.ALL), changePage = false))
        assertEquals(BrowserChange.FILTER, camera.changeTo(camera.copy(showOfflinePreviews = true), changePage = false))
    }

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

    @Test fun filterCountsOnlyTheLiveSelectionAndNeverRestoresDeletedPhotos() {
        val visible = setOf("a", "deleted")
        val available = setOf("a", "b", "c")
        fun apply(vararg ids: String) = selectionForCatalog(ids.toSet(), visible, available, emptySet(), filterChanged = true)
        assertEquals(QuerySelection(emptySet()), apply())
        assertEquals(QuerySelection(setOf("a")), apply("a"))
        assertEquals(QuerySelection(setOf("a"), "筛选后保留 1 张已选照片，移出 2 张"), apply("a", "b", "deleted"))
        assertEquals(QuerySelection(emptySet(), "已选的 2 张均不符合当前筛选，已取消选择"), apply("c", "b"))
    }

    @Test fun cameraSortKeepsTheEntireSelectionThroughEmptyAndPartialBatches() {
        val selected = linkedSetOf("a", "b", "hidden")
        val available = selected + "c"
        fun batch(visible: Set<String>, reading: Boolean) = selectionForCatalog(selected, visible, available, setOf("hidden"),
            filterChanged = false, cameraBatch = visible + "hidden", readingCatalog = reading)
        val starting = selectionForCatalog(selected, emptySet(), available, emptySet(), false, emptySet(), readingCatalog = true)
        assertEquals(QuerySelection(selected, deferred = true), starting)
        assertEquals(QuerySelection(selected, deferred = true), batch(setOf("a"), reading = true))
        assertEquals(QuerySelection(selected), batch(setOf("b", "a"), reading = false))
        assertEquals(QuerySelection(setOf("a", "hidden"), "相机批次更新后保留 2 张已选照片，移出 1 张"), batch(setOf("a"), reading = false))
        val replaced = selectionForCatalog(selected, setOf("c"), available, setOf("hidden"), false, cameraBatch = setOf("c"))
        assertEquals(QuerySelection(emptySet(), "相机批次已更新，已取消选择 3 张照片"), replaced)
    }

    @Test fun cameraReadDropsDeletedIdsButKeepsAvailablePhotosNotYetRead() {
        val result = selectionForCatalog(selected = setOf("seen", "pending", "deleted"), visible = setOf("seen"),
            available = setOf("seen", "pending", "other"), retained = setOf("deleted"), filterChanged = false,
            cameraBatch = setOf("seen"), readingCatalog = true)
        assertEquals(QuerySelection(setOf("seen", "pending"), deferred = true), result)
    }

    @Test fun ordinaryRefreshDoesNotProduceAFilterNoticeOrDeferBecauseOfAnUnrelatedCameraRead() {
        val result = selectionForCatalog(setOf("a", "b"), setOf("b"), setOf("a", "b"), emptySet(), false, readingCatalog = true)
        assertEquals(QuerySelection(setOf("b")), result)
    }
}
