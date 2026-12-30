package org.prooftray.app.domain

import org.junit.Assert.*
import org.junit.Test

class PhotoEditSessionTest {
    private val raw = PhotoAsset("raw", "content:raw", "a.NEF", MediaFormat.RAW)
    private val jpeg = PhotoAsset("jpeg", "content:jpeg", "b.JPG", MediaFormat.JPEG)
    private val frame = FrameTemplate(id = "user.test", name = "测试")
    private val look = ColorLookSettings(name = "测试调色", exposure = 1f)

    @Test fun bothEffectsCanDefaultToEnabled() {
        assertEquals(ExportEffects(true, true), defaultExportEffects(look, frame, listOf(jpeg)))
        assertEquals(ExportEffects(false, false), defaultExportEffects(ColorLookSettings(), null, listOf(jpeg)))
        assertEquals(ExportEffects(true, false), defaultExportEffects(look, null, listOf(jpeg)))
        assertEquals(ExportEffects(false, true), defaultExportEffects(ColorLookSettings(), frame, listOf(jpeg)))
    }
    @Test fun mixedSelectionDisablesOnlyTheLogDefault() {
        val log = ColorLookSettings(lutId = "a".repeat(64), usage = LutUsage.nlog)
        assertEquals(ExportEffects(false, true), defaultExportEffects(log, frame, listOf(raw, jpeg)))
        assertEquals(ExportEffects(true, true), defaultExportEffects(log, frame, listOf(raw)))
    }
    @Test fun exportDetourRetainsIndependentExplicitSwitches() {
        val draft = ExportDialogDraft(ExportPreferences(), color = false, frame = true)
        assertEquals(true, draft.copy(color = true).frame)
        assertEquals(false, draft.copy(frame = false).color)
    }

    @Test fun directoryDefaultHonorsGalleryAndExplicitPickerChoices() {
        val directory = ExportPreferences(destination = ExportDestination.DIRECTORY)
        val gallery = directory.copy(destination = ExportDestination.GALLERY)
        val last = "content://provider/tree/photos"
        assertEquals(last, initialExportDirectory(null, directory, last))
        assertNull(initialExportDirectory(null, gallery, last))
        assertNull(initialExportDirectory(null, directory, null))
        assertNull(initialExportDirectory(ExportDialogDraft(directory), directory, last))
        assertEquals(last, initialExportDirectory(ExportDialogDraft(directory, directory = last), gallery, last))
    }

    @Test fun previousEditWarningNamesOnlyEnabledEffectsAndCountsUneditedPhotos() {
        val photos = listOf(raw, jpeg)
        val edited = setOf(raw.id)
        assertEquals("沿用上次的调色「测试调色」和边框「测试」，将一并应用到这 2 张照片，其中 1 张未单独编辑",
            previousEditWarning(look, frame, ExportEffects(true, true), photos, edited))
        assertEquals("沿用上次的边框「测试」，将应用到当前这 2 张照片",
            previousEditWarning(look, frame, ExportEffects(false, true), photos, emptySet()))
        assertEquals("沿用上次的调色「测试调色」，将一并应用到这 2 张照片，其中 1 张未单独编辑",
            previousEditWarning(look, frame, ExportEffects(true, false), photos, edited))
        assertEquals("沿用上次的调色「测试调色」，将应用到当前照片",
            previousEditWarning(look, null, ExportEffects(true, true), listOf(jpeg), edited))
    }

    @Test fun sessionScopeDistinguishesSingleBatchAndPartiallyEditedTargets() {
        val edited = setOf("a", "b")
        val both = activeEditEffects(look, frame)
        assertEquals("沿用上次的调色和边框，将应用到当前照片", editSessionScopeNotice(setOf("c"), edited, both))
        assertEquals("沿用上次的调色，将应用到当前这 2 张照片",
            editSessionScopeNotice(setOf("c", "d"), edited, activeEditEffects(look, null)))
        assertEquals("沿用上次的边框，将一并应用到这 3 张照片，其中 2 张未单独编辑",
            editSessionScopeNotice(setOf("b", "c", "d"), edited, activeEditEffects(ColorLookSettings(), frame)))
        assertNull(editSessionScopeNotice(setOf("a"), edited, both))
        assertNull(editSessionScopeNotice(emptySet(), edited, both))
        assertNull(editSessionScopeNotice(setOf("c"), edited, activeEditEffects(ColorLookSettings(), null)))
    }

    @Test fun onlyEnabledCompatibleInheritedEffectsCanTriggerAnExportWarning() {
        val log = ColorLookSettings(lutId = "a".repeat(64), usage = LutUsage.nlog)
        assertEquals(ExportEffects(false, true), activeEditEffects(log, frame, allowLog = false))
        assertEquals(ExportEffects(true, true), activeEditEffects(log, frame, allowLog = true))
        val both = ExportEffects(true, true)
        val frameOnly = ExportEffects(false, true)
        assertEquals("沿用上次的边框「测试」，将应用到当前照片",
            previousEditWarning(log, frame, both, listOf(jpeg), emptySet()))
        assertEquals(frameOnly, both.intersect(frameOnly))
        assertEquals(frameOnly, frameOnly.intersect(both))
        assertEquals(ExportEffects(false, false), frameOnly.intersect(ExportEffects(true, false)))
        assertNull(previousEditWarning(look, frame, both.forFormat(ExportFormat.ORIGINAL), listOf(raw), emptySet()))
        assertNull(previousEditWarning(look, frame, both.forFormat(ExportFormat.TIFF), listOf(raw), emptySet()))
    }

    @Test fun editorAndSelectionsWithoutInheritedEffectsShowNoWarning() {
        val photos = listOf(jpeg)
        val both = ExportEffects(true, true)
        assertNull(previousEditWarning(look, frame, both, photos, null))
        assertNull(previousEditWarning(look, frame, both, photos, setOf(jpeg.id)))
        assertNull(previousEditWarning(look, frame, ExportEffects(false, false), photos, emptySet()))
        assertNull(previousEditWarning(ColorLookSettings(), null, both, photos, emptySet()))
    }

    @Test fun originalCopySuppressesBothEffectsWithoutChangingConversionChoices() {
        for (color in listOf(false, true)) {
            for (border in listOf(false, true)) {
                val choices = ExportEffects(color, border)
                assertEquals(ExportEffects(false, false), choices.forFormat(ExportFormat.ORIGINAL))
                assertEquals(choices, choices.forFormat(ExportFormat.JPEG))
                assertEquals(choices, choices.forFormat(ExportFormat.PNG))
            }
        }
    }
    @Test fun closingCanonicalizesIdentityAndClearsANullFrame() {
        val identity = ColorLookSettings(lutId = "a".repeat(64), strength = 0f)
        assertEquals(PhotoEditSession(null, frame), photoEditSession(identity, frame))
        assertEquals(PhotoEditSession(look, null), photoEditSession(look, null))
        assertEquals(PhotoEditSession(look, frame), photoEditSession(look, frame))
    }
}
