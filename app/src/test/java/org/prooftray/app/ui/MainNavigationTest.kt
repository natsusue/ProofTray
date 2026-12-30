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

    @Test fun queueConfirmationExpiresAcrossScreensAndReplacesOnlyOlderConfirmations() {
        val undo = UiNotice("undo", "照片已修改", "撤销", UiNoticeAction.UNDO_EDIT)
        val failure = UiNotice("error", "导出失败", "查看", UiNoticeAction.VIEW_EXPORTS)
        val queued = UiNotice("first", "已加入任务", "查看", UiNoticeAction.VIEW_IMPORTS, queueExpiresAt = 2500L)
        val latest = queued.copy(id = "second", queueExpiresAt = 3000L)
        assertEquals(listOf(undo, failure, latest), listOf(queued, undo, failure).withQueueConfirmation(latest))
        assertEquals(500L, latest.queueTimeLeft(2500L, onTasks = false))
        assertEquals(0L, latest.queueTimeLeft(3100L, onTasks = false))
        assertEquals(0L, latest.queueTimeLeft(1100L, onTasks = true))
        assertEquals(null, failure.queueTimeLeft(1100L, onTasks = true))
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

    @Test fun displayTimeoutUsesNoticeActionAndRespectsQueueExpiry() {
        val plain = UiNotice("plain", "模板已保存")
        assertEquals(1500L, plain.displayTimeoutMillis(1000L, onTasks = false))
        for (action in listOf(UiNoticeAction.VIEW_PHOTOS, UiNoticeAction.VIEW_IMPORTS, UiNoticeAction.VIEW_EXPORTS)) {
            val notice = UiNotice("result", "操作完成", "查看", action)
            assertEquals(2000L, notice.displayTimeoutMillis(1000L, onTasks = false))
        }
        val undo = UiNotice("undo", "照片已修改", "撤销", UiNoticeAction.UNDO_EDIT)
        assertEquals(4000L, undo.displayTimeoutMillis(1000L, onTasks = false))

        val queued = UiNotice("queued", "已加入任务", "查看", UiNoticeAction.VIEW_IMPORTS, queueExpiresAt = 2500L)
        assertEquals(500L, queued.displayTimeoutMillis(2000L, onTasks = false))
        assertEquals(0L, queued.displayTimeoutMillis(2600L, onTasks = false))
        assertEquals(0L, queued.displayTimeoutMillis(2000L, onTasks = true))
    }
}
