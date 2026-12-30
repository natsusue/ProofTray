package org.prooftray.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.AppTarget
import org.prooftray.app.camera.LocationSyncPhase
import org.prooftray.app.camera.LocationSyncState
import org.prooftray.app.camera.shouldAlertLocationEvent
import org.prooftray.app.locationSyncNotice
import org.prooftray.app.shouldEmitLocationNotice

class MainNavigationTest {
    @Test fun notificationActionsOpenTheirOwnDestinations() {
        assertEquals(AppTarget.IMPORT_TASKS, UiNoticeAction.VIEW_IMPORTS.appTarget())
        assertEquals(AppTarget.EXPORT_TASKS, UiNoticeAction.VIEW_EXPORTS.appTarget())
        assertEquals(AppTarget.PHOTOS, UiNoticeAction.VIEW_PHOTOS.appTarget())
        assertEquals(AppTarget.LOCATION, UiNoticeAction.VIEW_LOCATION.appTarget())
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

    @Test fun locationNoticesRemainVisibleOnTasksAndExpireIndependentlyOfQueueConfirmations() {
        val location = UiNotice("location", "已同步", "查看", UiNoticeAction.VIEW_LOCATION, queueExpiresAt = 3000L)
        val queued = UiNotice("queued", "已加入任务", "查看", UiNoticeAction.VIEW_IMPORTS, queueExpiresAt = 2500L)
        assertEquals(1000L, location.queueTimeLeft(2000L, onTasks = true))
        assertEquals(1000L, location.displayTimeoutMillis(2000L, onTasks = true))
        assertEquals(0L, location.displayTimeoutMillis(3000L, onTasks = false))
        assertEquals(2500L, location.copy(queueExpiresAt = null).displayTimeoutMillis(2000L, onTasks = true))
        assertEquals(0L, queued.queueTimeLeft(2000L, onTasks = true))
        val export = queued.copy(id = "export", action = UiNoticeAction.VIEW_EXPORTS)
        assertEquals(0L, export.queueTimeLeft(2000L, onTasks = true))
        assertEquals(listOf(location, queued), listOf(export, location).withQueueConfirmation(queued))
        val latest = location.copy(id = "latest")
        assertEquals(listOf(queued, latest), listOf(location, queued).withLocationNotice(latest))
    }

    @Test fun locationAlertsFollowOutcomesAndExplicitRequests() {
        val synced = LocationSyncPhase.SYNCED
        val failed = LocationSyncPhase.FAILED
        val paused = LocationSyncPhase.PAUSED
        assertTrue(shouldAlertLocationEvent(LocationSyncPhase.OFF, synced, manual = false))
        assertFalse(shouldAlertLocationEvent(synced, synced, manual = false))
        assertTrue(shouldAlertLocationEvent(synced, synced, manual = true))
        assertTrue(shouldAlertLocationEvent(synced, failed, false, nextError = "超时"))
        assertFalse(shouldAlertLocationEvent(failed, failed, false, "超时", "超时"))
        assertTrue(shouldAlertLocationEvent(failed, failed, true, "超时", "超时"))
        assertTrue(shouldAlertLocationEvent(failed, failed, false, "超时", "连接中断"))
        assertTrue(shouldAlertLocationEvent(failed, synced, manual = false))
        assertTrue(shouldAlertLocationEvent(synced, paused, manual = false))
        assertFalse(shouldAlertLocationEvent(paused, paused, manual = false))
        assertTrue(shouldAlertLocationEvent(paused, paused, manual = true))
        assertFalse(shouldAlertLocationEvent(synced, LocationSyncPhase.WAITING, manual = true))
        assertFalse(shouldAlertLocationEvent(failed, LocationSyncPhase.LOCATING, manual = true))
    }

    @Test fun silentLocationRefreshDoesNotReplayAnOldEventOnObserverRecreation() {
        val started = 100_000L
        val old = LocationSyncState(running = true, phase = LocationSyncPhase.SYNCED, eventSeq = 1L,
            lastSentMillis = started - 60_000L, updatedAtMillis = started - 60_000L)
        val refreshed = old.copy(lastSentMillis = started + 100L, accuracyMetres = 5f)
        assertFalse(shouldEmitLocationNotice(refreshed, null, started))
    }

    @Test fun freshLocationEventEmitsOnceAcrossDetachAndRebind() {
        val started = 100_000L
        val fresh = LocationSyncState(running = true, phase = LocationSyncPhase.SYNCED, eventSeq = 1L, updatedAtMillis = started)
        assertTrue(shouldEmitLocationNotice(fresh, null, started))
        val key = fresh.eventSeq to fresh.updatedAtMillis
        assertFalse(shouldEmitLocationNotice(LocationSyncState(), key, started))
        assertFalse(shouldEmitLocationNotice(fresh, key, started))
        assertTrue(shouldEmitLocationNotice(fresh, null, started + 1000L))
        assertFalse(shouldEmitLocationNotice(fresh, null, started + 1001L))
    }

    @Test fun restartedCameraProcessCanReuseLocationEventSequenceWithANewerTimestamp() {
        val started = 100_000L
        val previous = 1L to started
        val restarted = LocationSyncState(running = true, phase = LocationSyncPhase.SYNCED, eventSeq = 1L, updatedAtMillis = started + 5000L)
        assertTrue(shouldEmitLocationNotice(restarted, previous, started))
    }

    @Test fun locationNoticeFormatsOnlyResultsWithTheirOwnLifetimes() {
        val synced = LocationSyncState(running = true, phase = LocationSyncPhase.SYNCED, lastRoute = "索尼蓝牙", accuracyMetres = 4.5f)
        assertEquals("位置同步成功：索尼蓝牙 · 约 4 米" to 2000L, locationSyncNotice(synced))
        assertEquals("位置同步成功：相机" to 2000L, locationSyncNotice(synced.copy(lastRoute = null, accuracyMetres = null)))
        val failed = synced.copy(phase = LocationSyncPhase.FAILED, lastError = "定位超时", message = "定位不可用")
        assertEquals("位置同步失败：定位超时" to 3500L, locationSyncNotice(failed))
        assertEquals("位置同步失败：定位不可用" to 3500L, locationSyncNotice(failed.copy(lastError = null)))
        assertEquals("机身已暂停位置同步" to 3000L, locationSyncNotice(synced.copy(phase = LocationSyncPhase.PAUSED)))
        assertNull(locationSyncNotice(synced.copy(phase = LocationSyncPhase.WAITING)))
        assertNull(locationSyncNotice(synced.copy(phase = LocationSyncPhase.LOCATING)))
        assertNull(locationSyncNotice(LocationSyncState()))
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
