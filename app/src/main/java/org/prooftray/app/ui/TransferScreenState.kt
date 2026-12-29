package org.prooftray.app.ui

import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.task.TransferUiState
import org.prooftray.app.domain.ExportStatus
import org.prooftray.app.domain.ExportTask
import org.prooftray.app.domain.PhotoAsset

internal data class TransferScreenState(
    val downloads: List<TransferUiState>, val exports: List<ExportTask>, val assets: List<PhotoAsset>,
    val downloadsPaused: Boolean, val exportsPaused: Boolean
)

data class TaskQueueActions(
    val onPause: (Boolean) -> Unit, val onRetry: (String) -> Unit, val onCancel: (String) -> Unit, val onClearHistory: () -> Unit,
    val onRetryAll: (List<String>) -> Unit = { it.forEach(onRetry) }
)

data class TransferScreenActions(val downloads: TaskQueueActions, val exports: TaskQueueActions, val onOpenOutput: (String) -> Unit)

/** Adapt at the screen boundary; rows cannot reach camera pairing, library deletion or editor actions. */
internal fun LibraryUiState.transferState() = TransferScreenState(camera.tasks, tasks, assets, camera.paused, exportPaused)

internal enum class TaskView(val label: String) {
    ALL("全部"), ACTIVE("进行中"), AWAITING("等待恢复"), FAILED("需重试"), COMPLETED("已完成"), CANCELLED("已取消")
}

internal fun TransferUiState.taskView(): TaskView = if (awaitingResume) TaskView.AWAITING else status.taskView()

internal fun DownloadStatus.taskView(): TaskView = when (this) {
    DownloadStatus.QUEUED, DownloadStatus.RUNNING -> TaskView.ACTIVE
    DownloadStatus.WAITING -> TaskView.FAILED
    DownloadStatus.COMPLETED -> TaskView.COMPLETED
    DownloadStatus.CANCELLED -> TaskView.CANCELLED
}

internal fun ExportStatus.taskView(): TaskView = when (this) {
    ExportStatus.QUEUED, ExportStatus.RUNNING -> TaskView.ACTIVE
    ExportStatus.FAILED -> TaskView.FAILED
    ExportStatus.COMPLETED -> TaskView.COMPLETED
    ExportStatus.CANCELLED -> TaskView.CANCELLED
}
