package org.prooftray.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.domain.FilterSpec
import org.prooftray.app.domain.SortOrder

class FilterDialogTest {
    @Test fun applyingUnchangedFieldsPreservesTheExactFilter() {
        val advanced = FilterSpec(minimumIso = 100, maximumIso = 3200, minimumAperture = 1.4, maximumAperture = 11.0,
            minimumExposureSeconds = 1.0 / 320.0, maximumExposureSeconds = 2.5, minimumFocalLengthMm = 24.5, maximumFocalLengthMm = 200.0,
            tags = setOf("逗号，标签", "a"), sortOrder = SortOrder.SIZE, capturedAfterMillis = 123L, capturedBeforeMillis = 456L)
        for (initial in listOf(FilterSpec(), advanced, advanced.copy(minimumSizeBytes = 0L, maximumSizeBytes = 4_159_237L),
            advanced.copy(minimumSizeBytes = 9_007_199_254_740_993L, maximumSizeBytes = Long.MAX_VALUE))) {
            assertEquals(initial, initial.withFields(initial.toFields()))
            assertEquals(initial, initial.validateFields(initial.toFields()).filter)
        }
    }

    @Test fun editingOnlyOneSizePreservesTheOtherBoundaryAndRoundsFractionalBytes() {
        val initial = FilterSpec(minimumSizeBytes = 17L, maximumSizeBytes = Long.MAX_VALUE)
        val changed = initial.toFields() + ("sizeMin" to "0.1") + ("exposureMin" to "1/250")
        assertEquals(initial.copy(minimumSizeBytes = 104_858L, minimumExposureSeconds = 1.0 / 250.0), initial.withFields(changed))
        assertEquals(initial.copy(maximumSizeBytes = null), initial.withFields(initial.toFields() + ("sizeMax" to "")))
    }

    @Test fun validationPreservesExactBytesAndAcceptsFractionalExposure() {
        val initial = FilterSpec(maximumSizeBytes = Long.MAX_VALUE, tags = setOf("逗号，标签"), sortOrder = SortOrder.SIZE)
        val fields = initial.toFields() + ("exposureMin" to "1/250") + ("sizeMin" to "0")
        val validation = initial.validateFields(fields)
        assertEquals(initial.copy(minimumSizeBytes = 0L, minimumExposureSeconds = 1.0 / 250.0), validation.filter)
        assertTrue(validation.fieldErrors.isEmpty())
        assertNull(validation.firstErrorKey)
    }

    @Test fun validationChecksDatesEvenWhenTextFieldsAreUnchanged() {
        val initial = FilterSpec(capturedAfterMillis = 456L, capturedBeforeMillis = 123L)
        val validation = initial.validateFields(initial.toFields())
        assertNull(validation.filter)
        assertEquals("date", validation.firstErrorKey)
        assertEquals(mapOf("date" to "拍摄日期 的最小值不能大于最大值"), validation.fieldErrors)
    }

    @Test fun validationCollectsAllErrorsAndPrioritizesDisplayOrderOverParsingOrder() {
        val initial = FilterSpec()
        val fields = initial.toFields() + mapOf("sizeMin" to "2", "sizeMax" to "1", "isoMin" to "1.5",
            "apertureMin" to "0", "exposureMax" to "1/0", "focalMin" to "NaN")
        val validation = initial.validateFields(fields)
        assertNull(validation.filter)
        assertEquals("size", validation.firstErrorKey)
        assertEquals(setOf("size", "isoMin", "apertureMin", "exposureMax", "focalMin"), validation.fieldErrors.keys)
        assertEquals("ISO 必须为正整数", validation.fieldErrors["isoMin"])
        val corrected = initial.validateFields(fields + ("sizeMin" to "1"))
        assertEquals("iso", corrected.firstErrorKey)
        assertEquals(validation.fieldErrors - "size", corrected.fieldErrors)
    }

    @Test fun editingOneLimitPreservesTheOtherLimitsParseError() {
        val initial = FilterSpec()
        val fields = initial.toFields() + mapOf("isoMin" to "1.5", "isoMax" to "bad", "focalMax" to "0")
        val validation = initial.validateFields(fields)
        assertEquals("iso", validation.firstErrorKey)
        assertEquals(setOf("isoMin", "isoMax", "focalMax"), validation.fieldErrors.keys)
        val remaining = filterErrorsAfterEdit(validation.fieldErrors, "isoMax")
        assertEquals(setOf("isoMin", "focalMax"), remaining.keys)
        val corrected = initial.validateFields(fields + ("isoMax" to "800"))
        assertEquals(remaining, corrected.fieldErrors)
        assertEquals("iso", corrected.firstErrorKey)
    }

    @Test fun editingEitherLimitClearsTheRangeErrorAndKeepsOtherGroups() {
        val initial = FilterSpec()
        val fields = initial.toFields() + mapOf("isoMin" to "800", "isoMax" to "100", "sizeMax" to "-1")
        val errors = initial.validateFields(fields).fieldErrors
        assertEquals(setOf("iso", "sizeMax"), errors.keys)
        for (key in listOf("isoMin", "isoMax")) {
            assertEquals(errors - "iso", filterErrorsAfterEdit(errors, key))
        }
    }
}
