package org.prooftray.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.domain.ExportStatus

class TransferScreenStateTest {
    @Test fun downloadStatusesMapToTheirFilters() {
        val expected = mapOf(
            DownloadStatus.QUEUED to TaskView.ACTIVE, DownloadStatus.RUNNING to TaskView.ACTIVE,
            DownloadStatus.WAITING to TaskView.FAILED, DownloadStatus.COMPLETED to TaskView.COMPLETED,
            DownloadStatus.CANCELLED to TaskView.CANCELLED)
        assertEquals(expected, DownloadStatus.entries.associateWith { it.taskView() })
    }

    @Test fun exportStatusesMapToTheirFilters() {
        val expected = mapOf(
            ExportStatus.QUEUED to TaskView.ACTIVE, ExportStatus.RUNNING to TaskView.ACTIVE,
            ExportStatus.FAILED to TaskView.FAILED, ExportStatus.COMPLETED to TaskView.COMPLETED,
            ExportStatus.CANCELLED to TaskView.CANCELLED)
        assertEquals(expected, ExportStatus.entries.associateWith { it.taskView() })
    }
}
