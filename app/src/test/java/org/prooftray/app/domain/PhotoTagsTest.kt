package org.prooftray.app.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoTagsTest {
    private fun photo(id: String, vararg tags: String) = PhotoAsset(id, id, id, MediaFormat.JPEG, tags = tags.toSet())

    @Test fun tagInputAcceptsCommaSemicolonAndEnumerationSeparators() {
        assertEquals(setOf("Trip", "海边", "山", "夜景"), parseTagAdditions(" Trip，trip、海边；山; 夜景, ,"))
    }

    @Test fun summaryCountsPhotosOncePerTagAndKeepsFirstSpelling() {
        val photos = listOf(photo("1", " Trip ", "TRIP", "海边", ""), photo("2", "trip", "人像", "海边"), photo("3", "Trip"))
        assertEquals(TagSummary(setOf("Trip"), mapOf("海边" to 2, "人像" to 1)), summarizeTags(photos))
        assertEquals(TagSummary(emptySet(), emptyMap()), summarizeTags(emptyList()))
    }

    @Test fun editsTrimDeduplicateAndPreserveEachPhotosOtherTagsAndSpelling() {
        assertEquals(setOf("Trip"), applyTagEdits(setOf(" Trip ", "trip", ""), setOf(" "), setOf("")))
        val photos = listOf(photo("1", "Trip", " SEA ", "BIRDS"), photo("2", "trip", "山"))
        val updates = updatedTagRecords(photos, setOf(" trip ", " 新 ", "新", "  "), setOf(" sea ", "", "birds"))
        assertEquals(listOf(setOf("Trip", "新"), setOf("trip", "山", "新")), updates.map { it.tags })
    }

    @Test fun removingAPartialTagOnlyWritesPhotosThatHadIt() {
        val photos = listOf(photo("1", "保留", "Sun"), photo("2", "保留"))
        assertEquals(listOf(photo("1", "保留")), updatedTagRecords(photos, emptySet(), setOf(" SUN ")))
    }

    @Test fun emptyAndRedundantChangesHaveNoRecordsToWrite() {
        val photos = listOf(photo("1", " Trip ", "TRIP", ""), photo("2", "trip"))
        assertEquals(emptyList<PhotoAsset>(), updatedTagRecords(photos, emptySet(), emptySet()))
        assertEquals(emptyList<PhotoAsset>(), updatedTagRecords(photos, setOf("TRIP", "   "), setOf("other", "")))
    }

    @Test fun readdingARemovedTagPreservesExistingSpellingAndAddsItToMissingPhotos() {
        val photos = listOf(photo("1", "Trip"), photo("2"))
        assertEquals(listOf(photo("2", "trip")), updatedTagRecords(photos, setOf("trip"), setOf("Trip")))
    }
}
