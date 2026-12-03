package org.prooftray.app.ui

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset
import org.prooftray.app.domain.PhotoGroup

class BrowserGridTest {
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
