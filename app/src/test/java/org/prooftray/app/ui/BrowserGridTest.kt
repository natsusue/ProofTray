package org.prooftray.app.ui

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.prooftray.app.domain.DownloadState
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoGroup

class BrowserGridTest {
    @Test fun libraryJumpPrefersTheVisibleTargetAndOtherwiseMatchesTheOriginalByFileKey() {
        val target = PhotoAsset("camera", "", "a.nef", MediaFormat.RAW, downloadState = DownloadState.REMOTE, cameraFileKey = "file")
        val local = target.copy(id = "local", downloadState = DownloadState.DOWNLOADED)
        val excluded = listOf(target, local.copy(id = "hidden", hiddenFromLibrary = true), local.copy(id = "copy", companionOfId = target.id),
            local.copy(id = "export", derivedFromId = target.id), local.copy(id = "other", cameraFileKey = "different"))
        assertNull(visibleLibraryPhotoId(excluded, target))
        assertEquals(local.id, visibleLibraryPhotoId(excluded + local, target))
        assertEquals(local.id, visibleLibraryPhotoId(listOf(local.copy(id = "duplicate"), local), local))
        assertNull(visibleLibraryPhotoId(listOf(local.copy(cameraFileKey = null)), target.copy(cameraFileKey = null)))
    }

    @Test fun actualWidthSubtractsBothInsetsAndOnlyTheGapsBetweenTiles() {
        assertEquals(352f, gridTileWidthDp(360f, 1, false), 0.001f)
        assertEquals(85f, gridTileWidthDp(360f, 4, false), 0.001f)
        assertEquals(77.5f, gridTileWidthDp(360f, 4, true), 0.001f)
        assertEquals(98f, gridTileWidthDp(412f, 4, false), 0.001f)
        assertEquals(0f, gridTileWidthDp(20f, 1, true), 0.001f)
    }

    @Test fun normalTilesLeaveRoomForBothTouchTargets() {
        assertTrue(isDenseGridTile(104f))
        assertTrue(isDenseGridTile(107.99f))
        assertFalse(isDenseGridTile(108f))
        assertFalse(isDenseGridTile(gridTileWidthDp(360f, 3, false)))
        assertTrue(isDenseGridTile(gridTileWidthDp(360f, 3, true)))
        for (width in listOf(320f, 360f, 412f, 600f, 840f, 1440f)) {
            for (rail in listOf(false, true)) for (columns in 1..12) {
                val tile = gridTileWidthDp(width, columns, rail)
                if (!isDenseGridTile(tile)) assertTrue(tile >= 48f + 56f)
                if (width <= 412f && columns >= 4) assertTrue(isDenseGridTile(tile))
            }
        }
    }

    @Test fun groupActionsRecognizeMembersWithoutManualStackIdsAndRequireASingleGroup() {
        val raw = PhotoAsset("raw", "", "a.nef", MediaFormat.RAW)
        val jpeg = PhotoAsset("jpeg", "", "a.jpg", MediaFormat.JPEG)
        val other = jpeg.copy(id = "other")
        val pair = PhotoGroup("pair", listOf(raw, jpeg))
        val single = PhotoGroup("single", listOf(other))
        val groups = listOf(pair, single)
        assertTrue(groups.hasGroups())
        assertTrue(listOf(pair.copy(inferredBurst = true)).hasGroups())
        assertTrue(listOf(single.copy(members = listOf(other.copy(stackId = "stack")))).hasGroups())
        assertFalse(listOf(single).hasGroups())
        assertEquals(pair, groups.selectedGroup(setOf(raw.id)))
        assertEquals(pair, groups.selectedGroup(setOf(jpeg.id)))
        assertEquals(pair, groups.selectedGroup(setOf(raw.id, jpeg.id)))
        assertNull(groups.selectedGroup(setOf(jpeg.id, other.id)))
        assertNull(groups.selectedGroup(setOf(other.id)))
        assertNull(groups.selectedGroup(emptySet()))
    }

    @Test fun datesUseLocalMidnightAndHeadersDoNotChangeTileOrder() {
        val times = listOf("2026-01-02T16:05:00Z", "2026-01-02T16:00:00Z", "2026-01-02T15:59:59Z", null)
        val groups = times.mapIndexed { i, time ->
            val photo = PhotoAsset("p$i", "", "p$i", MediaFormat.JPEG, capturedAtMillis = time?.let { Instant.parse(it).toEpochMilli() })
            PhotoGroup(photo.id, listOf(photo))
        }
        val zone = ZoneId.of("Asia/Shanghai")
        val entries = browserGridItems(groups, dates = true, zone = zone)
        assertEquals(listOf("2026-01-03", "2026-01-02", "拍摄日期未知"), entries.filter { it.group == null }.map { it.day })
        assertEquals(groups.indices.toList(), entries.filter { it.group != null }.map { it.groupIndex })
        assertEquals(groups, browserGridItems(groups, false, zone).map { it.group })
    }
}
