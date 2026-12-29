package org.prooftray.app.camera

/** Shared by the settings screen and the service. Neither caller needs the other process's task representation. */
internal fun importHistoryBlockReason(statuses: Sequence<DownloadStatus>, automatic: AutoDownloadState): String? = when {
    statuses.any { it == DownloadStatus.QUEUED || it == DownloadStatus.RUNNING } -> "请先完成或取消排队中、进行中的导入任务"
    automatic.transferring || automatic.checking -> "正在检查或接收相机照片，请稍后再试"
    else -> null
}
