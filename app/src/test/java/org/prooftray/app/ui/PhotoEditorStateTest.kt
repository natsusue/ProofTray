package org.prooftray.app.ui

import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test
import org.prooftray.app.color.GlQuadBounds
import org.prooftray.app.color.glQuadBounds
import org.prooftray.app.domain.ColorLookSettings
import org.prooftray.app.domain.ExportDialogDraft
import org.prooftray.app.domain.ExportEffects
import org.prooftray.app.domain.ExportFormat
import org.prooftray.app.domain.ExportPreferences
import org.prooftray.app.domain.LutUsage
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoEditTab
import org.prooftray.app.domain.PreviewDimensions
import org.prooftray.app.domain.PreviewTransform
import org.prooftray.app.domain.editSessionScopeNotice
import org.prooftray.app.domain.previousEditWarning
import org.prooftray.app.frame.FrameTemplates

class PhotoEditorStateTest {
    private val previousLook = ColorLookSettings(name = "上次调色", exposure = .5f)
    private val previousFrame = FrameTemplates.blank()
    private val both = ExportEffects(true, true)
    private val neither = ExportEffects(false, false)

    private fun inheritedSession() = PhotoEditorState(listOf("a", "b"), "b", PhotoEditTab.COLOR, previousLook, previousFrame,
        sessionPhotoIds = setOf("a"))

    @Test fun editorLayoutUsesTheSameLandscapeBreakpointAndBoundedPortraitDeck() {
        assertTrue(useSideBySideEditLayout(640.dp, 360.dp))
        assertFalse(useSideBySideEditLayout(360.dp, 640.dp))
        assertFalse(useSideBySideEditLayout(479.dp, 360.dp))
        assertTrue(useSideBySideEditLayout(480.dp, 360.dp))
        assertTrue(useSideBySideEditLayout(700.dp, 900.dp))
        assertEquals(160.dp, editToolDeckHeight(320.dp))
        assertEquals(220.dp, editToolDeckHeight(400.dp))
        assertEquals(248.dp, editToolDeckHeight(500.dp))
        assertEquals(288.dp, editToolDeckHeight(640.dp))
        assertEquals(372.dp, editToolDeckHeight(1024.dp))
    }

    @Test fun colorPreviewFitsLandscapeAndPortraitAtTheCenterOfTheGlViewport() {
        val fit = PreviewTransform()
        assertEquals(GlQuadBounds(-1f, 1f, 0.5f, -0.5f), glQuadBounds(400, 300, PreviewDimensions(800, 300), fit))
        assertEquals(GlQuadBounds(-0.5f, 0.5f, 1f, -1f), glQuadBounds(300, 400, PreviewDimensions(300, 800), fit))
    }

    @Test fun zoomedGlQuadClampsPanAtTheEdgesAndInvertsScreenY() {
        val image = PreviewDimensions(800, 600)
        assertEquals(GlQuadBounds(-1f, 3f, 2f, -1f), glQuadBounds(400, 400, image, PreviewTransform(2f, 1f, -1f)))
        assertEquals(GlQuadBounds(-2.5f, 1.5f, 1f, -2f), glQuadBounds(400, 400, image, PreviewTransform(2f, -0.25f, 1f)))
    }

    @Test fun colorPreviewLimitsZoomAndPanToTheFittedPhotoAndRecentersAtFit() {
        val viewport = IntSize(400, 400)
        val image = PreviewDimensions(800, 400)
        val capped = PreviewTransform(16f, 9f, -9f).forColorPreview(viewport, image)
        assertEquals(8f, MAX_COLOR_PREVIEW_ZOOM, 0f)
        assertEquals(PreviewTransform(MAX_COLOR_PREVIEW_ZOOM, 3.5f, -1.5f), capped)
        assertEquals(PreviewTransform(), PreviewTransform(1f, 1f, -1f).forColorPreview(viewport, image))
        assertEquals(PreviewTransform(), PreviewTransform(0.5f, -1f, 1f).forColorPreview(viewport, image))
    }

    @Test fun originalToggleSurvivesReleaseButBothGesturesAndDirectAdjustmentsResumeTheEffect() {
        val comparison = ColorPreviewComparison()
        assertFalse(comparison.showingOriginal(holding = false))
        assertTrue(comparison.showingOriginal(holding = true))
        assertFalse(comparison.original)
        comparison.toggle()
        comparison.gesture(false)
        assertTrue(comparison.showingOriginal(holding = false))
        comparison.gesture(true)
        assertFalse(comparison.original)
        comparison.toggle()
        comparison.adjusting()
        assertFalse(comparison.showingOriginal(holding = false))
        assertTrue(comparison.showingOriginal(holding = true))
        comparison.toggle()
        comparison.toggle()
        assertFalse(comparison.original)
    }

    @Test fun inheritanceRequiresBothAnActiveEffectAndANewTarget() {
        val same = PhotoEditorState(listOf("a"), "a", PhotoEditTab.FRAME, previousLook, previousFrame, sessionPhotoIds = setOf("a", "b"))
        assertEquals(neither, same.inheritedEffects)
        same.clearInheritedEffects()
        assertFalse(same.hasChanges)
        val fresh = PhotoEditorState(listOf("b"), "b", PhotoEditTab.COLOR, ColorLookSettings(), null, sessionPhotoIds = setOf("a"))
        fresh.changeLook(previousLook)
        fresh.frameState.value.getOrThrow().replace(previousFrame)
        assertEquals(neither, fresh.inheritedEffects)
        val mixed = inheritedSession()
        assertEquals(both, mixed.inheritedEffects)
        assertNull(editSessionScopeNotice(setOf("a"), mixed.sessionPhotoIds, mixed.inheritedEffects))
    }

    @Test fun changingColorPreservesOnlyTheFrameWarningAndItsScopeAcrossRebinding() {
        val session = inheritedSession()
        session.beginColorGesture()
        session.changeLook(previousLook)
        session.endColorGesture()
        assertEquals(both, session.inheritedEffects)
        val custom = previousLook.copy(name = "新调色", exposure = 1f)
        session.changeLook(custom)
        val retained = checkNotNull(LibraryUiState(editor = session).copy(isLoading = true).editor)
        assertEquals(ExportEffects(false, true), retained.inheritedEffects)
        val assets = listOf(PhotoAsset("a", "content:a", "a.JPG", MediaFormat.JPEG), PhotoAsset("b", "content:b", "b.JPG", MediaFormat.JPEG))
        assertEquals("沿用上次的边框「${previousFrame.name}」，将一并应用到这 2 张照片，其中 1 张未单独编辑",
            previousEditWarning(custom, retained.frame.value, both.intersect(retained.inheritedEffects), assets, retained.sessionPhotoIds))
        retained.clearInheritedEffects()
        assertNull(retained.frame.value)
        assertFalse(retained.frameState.value.getOrThrow().enabled)
        assertEquals(custom, retained.look.value)
        assertEquals(neither, retained.inheritedEffects)
    }

    @Test fun editingTheFrameThenClearingInheritanceLeavesTheNewFrameIntact() {
        val session = inheritedSession()
        val editor = session.frameState.value.getOrThrow()
        editor.change { it.copy(custom = "新文字") }
        assertEquals(ExportEffects(true, false), session.inheritedEffects)
        session.lookKey.value = "preset:previous"
        session.clearInheritedEffects()
        assertEquals(ColorLookSettings(), session.look.value)
        assertNull(session.lookKey.value)
        assertEquals("新文字", session.frame.value?.custom)
        assertTrue(editor.enabled)
        assertEquals(neither, session.inheritedEffects)
    }

    @Test fun removingBothInheritedEffectsIsUndoableAndExplicitRestoresAreLocalEdits() {
        val session = inheritedSession()
        session.clearInheritedEffects()
        assertEquals(neither, session.inheritedEffects)
        assertTrue(session.look.value.isIdentity)
        assertNull(session.frame.value)
        assertFalse(session.requestClose())
        session.undoColor()
        session.frameState.value.getOrThrow().undo()
        assertEquals(previousLook, session.look.value)
        assertEquals(previousFrame, session.frame.value)
        assertEquals(neither, session.inheritedEffects)
        session.redoColor()
        session.frameState.value.getOrThrow().redo()
        assertEquals(neither, session.inheritedEffects)
    }

    @Test fun automaticLutRemovalDoesNotClaimTheUserEditedRemainingExposure() {
        val lut = previousLook.copy(lutId = "a".repeat(64))
        val session = PhotoEditorState(listOf("b"), "b", PhotoEditTab.COLOR, lut, null, sessionPhotoIds = setOf("a"))
        session.changeLook(lut.withoutLut(), userEdit = false)
        assertEquals(ExportEffects(true, false), session.inheritedEffects)
        session.changeLook(ColorLookSettings(), userEdit = false)
        assertEquals(neither, session.inheritedEffects)
    }

    @Test fun automaticLogRemovalCannotBeUndoneOrRedoneOnNonRawPhotos() {
        val session = PhotoEditorState(listOf("a"), "a", PhotoEditTab.COLOR, previousLook, null)
        val log = previousLook.copy(lutId = "a".repeat(64), usage = LutUsage.nlog)
        session.changeLook(log)
        session.changeLook(log.copy(exposure = 1f))
        session.changeLook(log.copy(exposure = 2f))
        session.undoColor()
        val compatible = session.look.value.withoutLut()
        session.beginColorGesture()
        session.sanitizeColorHistory(allowLog = false)
        session.changeLook(compatible, userEdit = false)
        session.endColorGesture()
        assertFalse(session.canRedoColor)
        session.undoColor()
        assertEquals(previousLook, session.look.value)
        assertFalse(session.canUndoColor)
        session.redoColor()
        assertEquals(compatible, session.look.value)
        assertFalse(session.look.value.usesLog)
    }

    @Test fun removingOneSessionEffectKeepsItsPhotoIdsUntilBothEffectsAreCleared() {
        val look = ColorLookSettings(exposure = 1f)
        val frame = FrameTemplates.blank()
        val ids = setOf("a", "b")
        val edited = LibraryUiState().withEditSession(look, frame, ids)
        assertEquals(ids, edited.withEditSession(look, null).sessionPhotoIds)
        assertEquals(ids, edited.withEditSession(ColorLookSettings(), frame).sessionPhotoIds)
        assertTrue(edited.withEditSession(ColorLookSettings(), null).sessionPhotoIds.isEmpty())
    }

    @Test fun browsingAnUnchangedDraftClosesWithoutConfirmation() {
        val session = PhotoEditorState(listOf("a", "b"), "a", PhotoEditTab.COLOR, ColorLookSettings(exposure = 1f), FrameTemplates.blank())
        session.tab.value = PhotoEditTab.FRAME
        session.index.intValue = 1
        session.frameState.value.getOrThrow().selectedId = "selection"
        assertFalse(session.hasChanges)
        assertTrue(session.requestClose())
        assertFalse(session.confirmingClose.value)
    }

    @Test fun changingAndRestoringTheLookUsesTheOpeningSnapshot() {
        val look = ColorLookSettings(name = "打开时的调色", exposure = 0.5f)
        val session = PhotoEditorState(listOf("a"), "a", PhotoEditTab.COLOR, look, null)
        session.look.value = look.copy(exposure = 1f)
        assertFalse(session.requestClose())
        assertTrue(session.confirmingClose.value)
        session.look.value = look
        assertTrue(session.requestClose())
        assertFalse(session.confirmingClose.value)
    }

    @Test fun restoringTheFrameStillWarnsBeforeLosingItsUndoHistory() {
        val template = FrameTemplates.blank()
        val session = PhotoEditorState(listOf("a"), "a", PhotoEditTab.FRAME, ColorLookSettings(), template)
        val editor = session.frameState.value.getOrThrow()
        editor.clear()
        assertFalse(session.requestClose())
        editor.undo()
        assertEquals(template, session.frame.value)
        assertTrue(editor.canRedo)
        assertFalse(session.requestClose())
    }

    @Test fun closeFinishesAnActiveGestureBeforeCheckingTheDraft() {
        val session = PhotoEditorState(listOf("a"), "a", PhotoEditTab.FRAME, ColorLookSettings(), FrameTemplates.blank())
        val editor = session.frameState.value.getOrThrow()
        editor.beginGesture()
        editor.change { it.copy(custom = "修改文字") }
        assertFalse(editor.canUndo)
        assertFalse(session.requestClose())
        assertTrue(editor.canUndo)
    }

    @Test fun removingPhotosClampsTheRetainedPageToTheLastRemainingPhoto() {
        val session = PhotoEditorState(listOf("a", "b", "c"), "c", PhotoEditTab.COLOR, ColorLookSettings(), null)
        session.clampIndex(2)
        assertEquals(1, session.index.intValue)
        session.clampIndex(1)
        assertEquals(0, session.index.intValue)
        session.clampIndex(0)
        assertEquals(0, session.index.intValue)
    }

    @Test fun returningToTheRetainedSessionKeepsDraftsPositionAndUndoHistory() {
        val template = FrameTemplates.blank()
        val session = PhotoEditorState(listOf("a", "b"), "a", PhotoEditTab.COLOR, ColorLookSettings(), template)
        val host = LibraryUiState(editor = session)
        val frame = session.frameState.value.getOrThrow()
        session.look.value = ColorLookSettings(name = "调整", exposure = 1f)
        session.tab.value = PhotoEditTab.FRAME
        session.index.intValue = 1
        frame.change { it.copy(custom = "保留文字") }
        assertFalse(session.requestClose())

        val rebound = checkNotNull(host.copy(isLoading = true).editor)
        assertSame(session, rebound)
        assertTrue(rebound.confirmingClose.value)
        assertTrue(rebound.hasChanges)
        assertEquals(1f, rebound.look.value.exposure)
        assertEquals(PhotoEditTab.FRAME, rebound.tab.value)
        assertEquals(1, rebound.index.intValue)
        assertEquals("保留文字", rebound.frame.value?.custom)
        rebound.frameState.value.getOrThrow().undo()
        assertEquals(template, rebound.frame.value)
        assertFalse(rebound.requestClose())
    }

    @Test fun exportDetourKeepsOutputChoicesAndDoesNotChangeTheLibrarySelection() {
        val choices = ExportDialogDraft(ExportPreferences(format = ExportFormat.PNG), color = false, frame = true)
        val session = PhotoEditorState(listOf("c"), "c", PhotoEditTab.FRAME, ColorLookSettings(), null, choices)
        session.exporting.value = true
        val host = LibraryUiState(selectedIds = setOf("a", "b"), editor = session, exportIds = listOf("c"))
        val rebound = host.copy(isLoading = true)
        assertEquals(setOf("a", "b"), rebound.selectedIds)
        assertEquals(listOf("c"), rebound.exportIds)
        assertEquals(choices, rebound.editor?.exportDraft?.value)
        assertTrue(checkNotNull(rebound.editor).exporting.value)
    }

    @Test fun lateResourceImportInvalidatesTheCurrentFramePanel() {
        val session = PhotoEditorState(listOf("a"), "a", PhotoEditTab.FRAME, ColorLookSettings(), FrameTemplates.blank())
        val importingPanel = session.frameState.value.getOrThrow()
        session.tab.value = PhotoEditTab.COLOR
        session.tab.value = PhotoEditTab.FRAME
        importingPanel.resourcesChanged()
        assertEquals(1, session.frameState.value.getOrThrow().resourcesRevision)
    }
}
