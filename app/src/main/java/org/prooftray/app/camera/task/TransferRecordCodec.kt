package org.prooftray.app.camera.task

import org.json.JSONObject
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.DownloadChannel
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.data.RecordCodec
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

/** Disk format. Changes to IPC and live progress must never affect this representation. */
internal object TransferRecordCodec {
    fun encode(task: TransferTask): JSONObject = JSONObject().apply {
        put("schema", 3)
        put("id", task.id)
        put("owner", JSONObject().apply {
            put("source", task.owner.sourceId)
            put("make", task.owner.make?.name)
            put("cameraId", task.owner.cameraId)
        })
        put("object", JSONObject().apply {
            put("asset", RecordCodec.encodeAsset(task.photo.asset))
            put("handle", task.photo.handle)
            put("storage", task.photo.storage)
            put("captured", task.photo.captured)
            put("volume", task.photo.volume)
            put("selection", task.photo.selectionStamp)
            put("version", task.photo.catalogVersion)
        })
        put("checkpoint", JSONObject().apply {
            val file = task.output
            put("uri", file.uri)
            put("stamp", file.stamp)
            put("synced", file.synced)
            put("candidate", file.candidate)
            put("prepared", file.prepared)
            put("payload", file.payload)
            put("format", file.format.name)
            put("issue", file.issue?.name)
        })
        put("batch", task.batchId)
        put("channel", task.channel.name)
        put("requested", task.requested.name)
        put("delivered", task.variant.name)
        put("automatic", task.automatic)
        put("onDisconnect", task.onDisconnect.name)
        put("resume", task.resume.name)
        put("status", task.status.name)
        put("message", task.message)
        put("cancel", task.cancelRequested)
        put("missingUri", task.missingUri)
    }

    fun decode(json: JSONObject): TransferTask {
        require(json.getInt("schema") == 3)
        val owner = with(json.getJSONObject("owner")) {
            TransferOwner(optionalString("make")?.let(CameraMake::valueOf), optionalString("cameraId"), getString("source"))
        }
        val photo = with(json.getJSONObject("object")) {
            RemotePhoto(RecordCodec.decodeAsset(getJSONObject("asset")), getLong("handle"), getLong("storage"),
                owner.sourceId, getString("captured"), if (isNull("selection")) null else getLong("selection"),
                optionalString("volume"), if (isNull("version")) null else getInt("version"))
        }
        val file = with(json.getJSONObject("checkpoint")) {
            FileCheckpoint(optionalString("uri"), optionalString("stamp"), getLong("synced"), getLong("prepared"),
                getLong("payload"), MediaFormat.valueOf(getString("format")), optionalString("issue")?.let(FileIssue::valueOf), getLong("candidate"))
        }
        return with(json) {
            TransferTask(getString("id"), photo, owner, DownloadChannel.valueOf(getString("channel")),
                DownloadVariant.valueOf(getString("requested")), DownloadVariant.valueOf(getString("delivered")),
                getBoolean("automatic"), getString("batch"), ResumeAction.valueOf(getString("onDisconnect")),
                ResumeAction.valueOf(getString("resume")), DownloadStatus.valueOf(getString("status")),
                getString("message"), file, getBoolean("cancel"), optionalString("missingUri"))
        }
    }

    private fun JSONObject.optionalString(name: String) = if (isNull(name)) null else getString(name)
}
