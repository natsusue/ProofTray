package org.prooftray.app.camera

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ImportHistoryPolicyTest {
    @Test fun queuedAndRunningImportsBlockClearingEvenBeforeAnOutputExists() {
        for (status in listOf(DownloadStatus.QUEUED, DownloadStatus.RUNNING)) {
            assertNotNull(importHistoryBlockReason(sequenceOf(status), AutoDownloadState()))
        }
    }

    @Test fun bluetoothCheckingAndTransferringAlsoBlockClearing() {
        assertNotNull(importHistoryBlockReason(emptySequence(), AutoDownloadState(checking = true)))
        assertNotNull(importHistoryBlockReason(emptySequence(), AutoDownloadState(transferring = true)))
    }

    @Test fun idleAndFinishedOrWaitingTasksDoNotBlockClearing() {
        val idle = sequenceOf(DownloadStatus.COMPLETED, DownloadStatus.CANCELLED, DownloadStatus.WAITING)
        assertNull(importHistoryBlockReason(idle, AutoDownloadState(watching = true)))
    }
}
