package org.prooftray.app.camera.task

import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.DownloadChannel
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset

/** Persisted ownership. A missing make is allowed only for a historical task with an unconfirmed source. */
internal data class TransferOwner(val make: CameraMake?, val cameraId: String?, val sourceId: String) {
    val stable: Boolean get() = sourceId.isNotBlank() && !sourceId.startsWith("session:")

    fun accepts(active: TransferOwner): Boolean =
        sourceId == active.sourceId && (make == null || make == active.make) && (cameraId == null || cameraId == active.cameraId)
}

/** The importer specifies the required action when work loses its live source. */
internal enum class ResumeAction { RETRY, RECONNECT, CONFIRM_BATCH, NEW_OFFER, RESELECT }

internal enum class FileIssue { UNVERIFIED, MISSING }

/** Journaled bytes have passed fsync. A pre-v3 candidate offset must be checked against the file before use. */
internal data class FileCheckpoint(
    val uri: String? = null, val stamp: String? = null, val synced: Long = 0, val prepared: Long = 0,
    val payload: Long = 0, val format: MediaFormat = MediaFormat.JPEG, val issue: FileIssue? = null, val candidate: Long = 0
) {
    init { require(synced >= 0 && prepared >= 0 && payload >= 0 && candidate >= 0) }
    val review: Boolean get() = issue != null
    val offset: Long get() = if (synced > 0) synced else candidate
}

internal data class TransferTask(
    val id: String, val photo: RemotePhoto, val owner: TransferOwner,
    val channel: DownloadChannel = DownloadChannel.WIFI, val requested: DownloadVariant = DownloadVariant.ORIGINAL,
    val variant: DownloadVariant = requested, val automatic: Boolean = false, val batchId: String = id,
    val onDisconnect: ResumeAction = ResumeAction.RECONNECT, val resume: ResumeAction = ResumeAction.RETRY,
    val status: DownloadStatus = DownloadStatus.QUEUED, val message: String = "等待导入",
    val output: FileCheckpoint = FileCheckpoint(), val cancelRequested: Boolean = false, val missingUri: String? = null
) {
    init {
        require(id.isNotBlank() && batchId.isNotBlank())
        require(owner.sourceId == photo.cameraIdentity)
    }

    val pending: Boolean get() = status != DownloadStatus.COMPLETED && status != DownloadStatus.CANCELLED
    val expectedBytes: Long get() = if (variant == DownloadVariant.ORIGINAL) photo.asset.sizeBytes else output.payload
    val needsPublication: Boolean get() = output.prepared > 0L && output.uri != null && pending && !cancelRequested
    private val needsSelection: Boolean get() = resume == ResumeAction.RESELECT || onDisconnect == ResumeAction.RESELECT
    val canTransfer: Boolean get() = pending && !cancelRequested && !output.review && output.prepared == 0L && !needsSelection
    val canRetry: Boolean get() = when (status) {
        DownloadStatus.CANCELLED -> output.uri == null && owner.stable && !needsSelection
        DownloadStatus.WAITING -> output.review || needsPublication || (resume != ResumeAction.NEW_OFFER && !needsSelection)
        else -> false
    }
    val sessionApproved: Boolean get() = status == DownloadStatus.WAITING && resume == ResumeAction.RECONNECT &&
        onDisconnect != ResumeAction.RECONNECT
    val awaitingResume: Boolean get() = status == DownloadStatus.WAITING && !output.review &&
        (needsPublication || resume == ResumeAction.RECONNECT || resume == ResumeAction.CONFIRM_BATCH || resume == ResumeAction.NEW_OFFER)
    val canClearHistory: Boolean get() = status == DownloadStatus.COMPLETED ||
        (output.uri == null && !output.review &&
            (status == DownloadStatus.CANCELLED || (status == DownloadStatus.WAITING && !awaitingResume && !needsSelection)))

    /** A crash between the final synced original block and PREPARE leaves a locally verifiable file. */
    fun recoverCompletedWrite(): TransferTask {
        if (variant != DownloadVariant.ORIGINAL || !pending || cancelRequested || output.review || output.prepared != 0L ||
            output.uri == null || output.stamp == null || output.candidate != 0L || output.synced <= 0L || output.synced != expectedBytes) return this
        return copy(output = output.copy(prepared = output.synced))
    }

    fun waitForSource(): TransferTask {
        if (needsPublication) return copy(status = DownloadStatus.WAITING, resume = ResumeAction.RETRY, message = "副本已写完，等待完成相册保存")
        val action = if (owner.stable) onDisconnect else ResumeAction.RESELECT
        val reason = when (action) {
            ResumeAction.RECONNECT -> "连接已断开，等待原机身和文件复核"
            ResumeAction.NEW_OFFER -> "等待机身重新发送本批选片"
            ResumeAction.CONFIRM_BATCH -> "重连后请确认继续本批手机选片"
            ResumeAction.RESELECT -> "缺少可核实的机身身份，请重新选择照片"
            ResumeAction.RETRY -> "传输中断，请重新确认相机文件"
        }
        return copy(status = DownloadStatus.WAITING, resume = action, message = reason)
    }

    fun stoppedAfterJournalFailure(cancelled: Boolean) = copy(
        status = if (cancelled) DownloadStatus.CANCELLED else DownloadStatus.WAITING,
        cancelRequested = cancelled, resume = ResumeAction.RETRY,
        output = if (output.uri == null) output else output.copy(issue = FileIssue.UNVERIFIED),
        message = "未能保存导入进度，请检查手机剩余空间后重试"
    )

    fun snapshot(received: Long = output.synced) = TransferUiState(
        id, photo.asset, owner.sourceId, status, message, channel, requested, variant, output.format, received, expectedBytes,
        if (status == DownloadStatus.COMPLETED) output.uri else null, batchId, awaitingResume, canClearHistory,
        canRetry = canRetry,
        confirmResume = resume == ResumeAction.CONFIRM_BATCH && status == DownloadStatus.WAITING && canTransfer,
        cleanupAvailable = status == DownloadStatus.CANCELLED && output.uri != null
    )
}

/** Public, immutable projection for the UI process. It never grants access to a pending URI or camera handle. */
data class TransferUiState(
    val id: String, val asset: PhotoAsset, val sourceId: String, val status: DownloadStatus, val message: String,
    val channel: DownloadChannel, val requestedVariant: DownloadVariant, val variant: DownloadVariant,
    val portableFormat: MediaFormat, val received: Long, val expectedBytes: Long, val outputUri: String?, val batchId: String,
    val awaitingResume: Boolean, val canClearHistory: Boolean, val canRetry: Boolean, val confirmResume: Boolean,
    val cleanupAvailable: Boolean
) {
    val pending: Boolean get() = status != DownloadStatus.COMPLETED && status != DownloadStatus.CANCELLED
}
