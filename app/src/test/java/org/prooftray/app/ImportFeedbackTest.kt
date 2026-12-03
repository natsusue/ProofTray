package org.prooftray.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ImportFeedbackTest {
    @Test fun automaticSummaryResumesTheSavedCountAndResetsOnANewLocalDay() {
        assertEquals(7, automaticImportTotal(day = 100, lastDay = 100, previous = 5, added = 2))
        assertEquals(2, automaticImportTotal(day = 101, lastDay = 100, previous = 5, added = 2))
    }
}
