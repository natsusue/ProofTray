package org.prooftray.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoListChangeTest {
    private val photo = PhotoAsset("1", "content:photo", "photo", MediaFormat.JPEG, rating = 3, pickState = PickState.PICKED, tags = setOf("Trip"))

    @Test fun undoRestoresEachPhotosOwnMarksAndKeepsNewMetadata() {
        val photos = listOf(photo, photo.copy(id = "2", rating = 5, pickState = PickState.REJECTED, tags = setOf("海边")))
        for (original in photos) {
            val edited = original.copy(rating = 0, pickState = PickState.UNMARKED, tags = setOf("新"))
            val change = PhotoListChange(original, edited)
            assertEquals(original.copy(width = 4000), change.restore(edited.copy(width = 4000)))
        }
    }

    @Test fun undoSkipsFieldsEditedAgainAndNeverReappliesAnUndo() {
        val edited = photo.copy(rating = 0, tags = emptySet())
        val change = PhotoListChange(photo, edited)
        assertEquals(photo.copy(rating = 1), change.restore(edited.copy(rating = 1)))
        assertNull(change.restore(edited.copy(rating = 1, tags = setOf("后加"))))
        assertNull(change.restore(photo))
    }

    @Test fun restoringListMembershipPreservesLaterMarksAndImportHistory() {
        val listed = photo.copy(inImportList = true, importedAtMillis = 123)
        for (removed in listOf(listed.copy(hiddenFromLibrary = true), listed.copy(inImportList = false))) {
            assertEquals(listed.copy(rating = 5), PhotoListChange(listed, removed).restore(removed.copy(rating = 5)))
        }
    }

    @Test fun laterViewerRatingsSupersedeOnlyTheRatingUndoForThatPhoto() {
        val rated = photo.copy(rating = 5)
        val viewerRating = PhotoListChange(rated, rated.copy(rating = 2))
        assertTrue(PhotoListChange(photo, rated).overlapsViewerMark(viewerRating))
        assertFalse(PhotoListChange(photo, photo.copy(pickState = PickState.REJECTED)).overlapsViewerMark(viewerRating))
        assertFalse(PhotoListChange(photo, photo.copy(tags = emptySet())).overlapsViewerMark(viewerRating))
    }
}
