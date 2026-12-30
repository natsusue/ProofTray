package org.prooftray.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.camera.LocationSyncPhase
import org.prooftray.app.camera.LocationSyncState
import java.time.LocalDateTime
import java.time.ZoneId

class LocationSyncUiTest {
    @Test fun disabledSyncIsNeutralUnlessStartupFailedWithAReason() {
        val off = locationSyncPresentation(false, LocationSyncState())
        assertEquals("未开启", off.badge)
        assertEquals("定位关闭", off.cardBadge)
        assertEquals("关闭", off.settingsSummary)
        assertEquals(StatusTone.NEUTRAL, off.tone)
        assertFalse(off.isFailure)

        val failed = LocationSyncState(phase = LocationSyncPhase.FAILED, lastError = "无法启动位置服务")
        val info = locationSyncPresentation(false, failed)
        assertEquals("启动失败", info.badge)
        assertEquals("定位失败", info.cardBadge)
        assertEquals("关闭 · 上次启动失败", info.settingsSummary)
        assertEquals(failed.lastError, info.detail)
        assertEquals(StatusTone.ERROR, info.tone)
        assertTrue(info.isFailure)
        assertEquals(off, locationSyncPresentation(false, failed.copy(lastError = " ")))
    }

    @Test fun enabledSyncWithStoppedServiceNeedsRestart() {
        val info = locationSyncPresentation(true, LocationSyncState())
        assertEquals("未运行", info.badge)
        assertEquals("定位未运行", info.cardBadge)
        assertEquals("未运行 · 点此恢复", info.settingsSummary)
        assertEquals(StatusTone.ERROR, info.tone)
        assertTrue(info.isFailure)
        assertTrue(info.needsRestart)
    }

    @Test fun waitingForCameraOffersConnectionButNikonStandbyDoesNot() {
        val waiting = LocationSyncState(running = true, phase = LocationSyncPhase.WAITING, message = "等待连接", waitingForCamera = true)
        val camera = locationSyncPresentation(true, waiting)
        assertEquals("等待相机", camera.badge)
        assertEquals("定位等相机", camera.cardBadge)
        assertEquals("等待相机连接", camera.settingsSummary)
        assertTrue(camera.needsCamera)

        val standby = locationSyncPresentation(true, waiting.copy(waitingForCamera = false))
        assertEquals("待机中", standby.badge)
        assertEquals("定位待机", standby.cardBadge)
        assertEquals("已开启 · 待机中", standby.settingsSummary)
        assertEquals(StatusTone.NEUTRAL, standby.tone)
        assertFalse(standby.needsCamera)
    }

    @Test fun locatingShowsNeutralProgress() {
        val info = locationSyncPresentation(true, LocationSyncState(running = true, phase = LocationSyncPhase.LOCATING))
        assertEquals("定位中", info.badge)
        assertEquals("正在定位", info.cardBadge)
        assertEquals("定位中…", info.settingsSummary)
        assertTrue(info.loading)
        assertEquals(StatusTone.NEUTRAL, info.tone)
    }

    @Test fun syncedSummaryIncludesRouteAndTimeAndAvoidsRepeatingDetails() {
        val synced = LocationSyncState(running = true, phase = LocationSyncPhase.SYNCED, message = "位置已写入",
            lastRoute = "蓝牙", accuracyMetres = 8.7f, lastSentMillis = 1L)
        val info = locationSyncPresentation(true, synced, "09:05")
        assertEquals("已同步", info.badge)
        assertEquals("定位已同步", info.cardBadge)
        assertEquals("已同步 · 蓝牙 · 09:05", info.settingsSummary)
        assertEquals(synced.message, info.detail)
        assertEquals(StatusTone.ACCENT, info.tone)
        assertEquals("蓝牙 · 约 8 米", locationSuccessCaption(synced, "09:05:03"))
        assertEquals("", locationSuccessCaption(synced.copy(message = "已通过蓝牙同步位置，精度约 8 米"), "09:05:03"))
        assertEquals("已同步", locationSyncPresentation(true, synced.copy(lastRoute = null)).settingsSummary)
    }

    @Test fun pausedSyncUsesTheCameraMessageWhenNoErrorIsAvailable() {
        val paused = LocationSyncState(running = true, phase = LocationSyncPhase.PAUSED, message = "机身暂停位置关联")
        val info = locationSyncPresentation(true, paused)
        assertEquals("已暂停", info.badge)
        assertEquals("定位已暂停", info.cardBadge)
        assertEquals("机身已暂停", info.settingsSummary)
        assertEquals(paused.message, info.detail)
        assertEquals(StatusTone.ERROR, info.tone)
        assertTrue(info.isFailure)
        assertFalse(info.needsRestart)
    }

    @Test fun failurePreservesErrorAndPreviousSuccess() {
        val failed = LocationSyncState(phase = LocationSyncPhase.FAILED, message = "等待重试", lastError = "手机定位开关未开启")
        val info = locationSyncPresentation(true, failed)
        assertEquals("同步失败", info.badge)
        assertEquals("定位失败", info.cardBadge)
        assertEquals("同步失败", info.settingsSummary)
        assertEquals(failed.lastError, info.detail)
        assertEquals(StatusTone.ERROR, info.tone)
        assertTrue(info.isFailure)
        assertFalse(info.needsRestart)
        assertEquals("", locationSuccessCaption(failed, null))
        val previous = failed.copy(lastSentMillis = 1L, lastRoute = "Wi-Fi", accuracyMetres = 12.5f)
        assertEquals("上次成功：09:05:03 · Wi-Fi · 精度约 12 米", locationSuccessCaption(previous, "09:05:03"))
    }

    @Test fun clockUsesLocalTimeAndOmitsMissingTimestamps() {
        assertNull(formatLocationClock(0L))
        assertNull(formatLocationClock(-1L))
        val millis = LocalDateTime.of(2026, 1, 15, 9, 5, 3).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals("09:05:03", formatLocationClock(millis))
        assertEquals("09:05", formatLocationClock(millis, withSeconds = false))
    }
}
