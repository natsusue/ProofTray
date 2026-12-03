package org.prooftray.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.prooftray.app.AppTarget

class MainNavigationTest {
    @Test fun notificationActionsOpenTheirOwnDestinations() {
        assertEquals(AppTarget.IMPORT_TASKS, UiNoticeAction.VIEW_IMPORTS.appTarget())
        assertEquals(AppTarget.EXPORT_TASKS, UiNoticeAction.VIEW_EXPORTS.appTarget())
        assertEquals(AppTarget.PHOTOS, UiNoticeAction.VIEW_PHOTOS.appTarget())
        assertEquals(null, UiNoticeAction.UNDO_EDIT.appTarget())
    }

    @Test fun everyLegacyOrdinalFallsBackToLibrary() {
        for (ordinal in -1..5) assertEquals(MainTab.LIBRARY, restoredMainTab(ordinal))
    }

    @Test fun currentNamesRestoreWithoutDependingOnOrder() {
        for (tab in MainTab.entries) assertEquals(tab, restoredMainTab(tab.name))
    }

    @Test fun removedOrUnknownTabsFallBackSafely() {
        for (saved in listOf(null, "CAMERA", "UNKNOWN", "2", listOf(2))) {
            assertEquals(MainTab.LIBRARY, restoredMainTab(saved))
        }
    }
}
