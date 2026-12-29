package org.prooftray.app.camera.migration

import org.json.JSONObject
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.DownloadChannel
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.cameraSerial
import org.prooftray.app.camera.cameraSerialMatches
import org.prooftray.app.camera.restoredCameraMessage
import org.prooftray.app.camera.task.FileCheckpoint
import org.prooftray.app.camera.task.FileIssue
import org.prooftray.app.camera.task.ResumeAction
import org.prooftray.app.camera.task.TransferOwner
import org.prooftray.app.camera.task.TransferTask
import org.prooftray.app.data.RecordCodec
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.SavedCamera

/** One-way reader for the file journal and both payload formats that used SQLite user_version 2. */
internal class LegacyTransfers(private val cameras: List<SavedCamera>) {
    fun decode(item: JSONObject): TransferTask = with(item) {
        val source = getString("camera")
        val channel = DownloadChannel.valueOf(optString("channel", DownloadChannel.WIFI.name))
        val selection = if (isNull("sonySelection")) null else getLong("sonySelection")
        val version = optInt("sonyVersion", -1).takeIf { it >= 0 }
        // Only the classic data path wrote BLUETOOTH rows in these formats. A saved selection is never evidence.
        val bluetooth = channel == DownloadChannel.BLUETOOTH
        val contents = selection != null || version != null
        require(!bluetooth || !contents)
        val make = when {
            bluetooth -> CameraMake.NIKON
            contents -> CameraMake.SONY
            else -> null
        }
        val candidates = matchingBodies(source, make, bluetooth)
        val saved = candidates.singleOrNull()
        val owner = TransferOwner(make ?: saved?.make, saved?.id, source)
        val reselect = !owner.stable || candidates.size > 1
        val id = getString("id")
        val photo = RemotePhoto(RecordCodec.decodeAsset(getJSONObject("asset")), getLong("handle"), getLong("storage"),
            source, getString("captured"), selection, optional("volume"), version)
        val automatic = optBoolean("automatic", false)
        val variant = DownloadVariant.valueOf(optString("variant", DownloadVariant.ORIGINAL.name))
        val status = DownloadStatus.valueOf(getString("status"))
        val cancelled = status == DownloadStatus.CANCELLED || optBoolean("cancelRequested")
        val uri = optional("output")
        val stamp = optional("outputStamp")
        val received = optLong("received", 0L)
        // Legacy received may be UI progress. Its value is only a candidate until both endpoints are verified.
        val trusted = !isNull("preparedBytes") && stamp != null && uri != null
        val file = FileCheckpoint(uri = uri, stamp = stamp, synced = if (trusted) received else 0L,
            candidate = if (!trusted && variant == DownloadVariant.ORIGINAL) received else 0L,
            prepared = if (trusted) optLong("preparedBytes") else 0L, payload = optLong("payloadBytes"),
            format = MediaFormat.valueOf(optString("portableFormat", MediaFormat.JPEG.name)),
            issue = if (optBoolean("protectedOutput") || (uri == null && received > 0)) FileIssue.UNVERIFIED else null)
        val lost = when {
            reselect -> ResumeAction.RESELECT
            selection != null -> ResumeAction.NEW_OFFER
            !automatic && version != null -> ResumeAction.CONFIRM_BATCH
            else -> ResumeAction.RECONNECT
        }
        val resume = when {
            cancelled -> ResumeAction.RETRY
            reselect -> ResumeAction.RESELECT
            selection != null -> ResumeAction.NEW_OFFER
            optBoolean("confirmResume") -> ResumeAction.CONFIRM_BATCH
            optBoolean("resumeOnConnect", received > 0) -> ResumeAction.RECONNECT
            else -> ResumeAction.RETRY
        }
        val task = TransferTask(id, photo, owner, channel,
            requested = DownloadVariant.valueOf(optString("requestedVariant", variant.name)), variant = variant,
            automatic = automatic, batchId = optString("batchId", id).ifBlank { id }, onDisconnect = lost, resume = resume,
            status = status, message = restoredCameraMessage(optString("message")), output = file, cancelRequested = cancelled)
        when {
            status == DownloadStatus.COMPLETED -> task.copy(cancelRequested = false)
            cancelled -> task.copy(status = DownloadStatus.CANCELLED, resume = ResumeAction.RETRY)
            reselect || status == DownloadStatus.RUNNING || status == DownloadStatus.QUEUED -> task.waitForSource()
            else -> task
        }
    }

    private fun matchingBodies(source: String, make: CameraMake?, bluetooth: Boolean): List<SavedCamera> {
        val compatible = cameras.filter { make == null || it.make == make }
        val direct = compatible.filter {
            (it.wifiSourceId.isNotBlank() && it.wifiSourceId == source) ||
                (bluetooth && it.transferAddress.isNotBlank() && source.equals("bluetooth:${it.transferAddress}", true))
        }
        if (direct.isNotEmpty() || !bluetooth || source.startsWith("bluetooth:", true)) return direct
        // Classic Bluetooth could save model:serial before the first Wi-Fi connection established a wifiSourceId.
        val serial = cameraSerial(source.substringAfterLast(':', "")) ?: return emptyList()
        return compatible.filter { camera ->
            cameraSerial(camera.serial)?.let { cameraSerialMatches(serial, it) } == true
        }
    }

    private fun JSONObject.optional(key: String) = if (isNull(key)) null else getString(key).takeIf { it.isNotBlank() }
}
