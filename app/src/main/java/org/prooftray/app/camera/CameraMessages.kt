package org.prooftray.app.camera

import java.net.URI
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.prooftray.app.camera.sony.SonyAccess
import org.prooftray.app.camera.task.TransferUiState
import org.prooftray.app.data.RecordCodec
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

/** Explicit value-only messages. The UI never owns a GATT client, socket, file descriptor for a photo, or queue writer. */
internal enum class CameraCommand {
    VISIBLE, SYNC, CONNECT, WAKE, RETRY_CONNECTION, DISCONNECT, DISCONNECT_WIFI, DISCONNECT_CONTROL,
    DISCOVER_STA, SCAN, STOP_SCAN, PAIR, REPAIR, DISCOVER_CLASSIC, PAIRED_DEVICES, ASSIGN_BLUETOOTH, SELECT, REMOVE,
    RECEIVE_SELECTION, CANCEL_SELECTION, RESUME_SONY_BATCH, ANSWER_PROMPT, START_REGISTRATION,
    BLUETOOTH, CHECK_TRANSFERS, CHECK_WMU, RESUME_AUTO, REFRESH, DIAGNOSTICS, SORT, BATCH_SIZE, LOAD, AUTO_LOAD,
    STOP_READING, JUMP, PREVIEW, INSPECT, END_PREVIEW, ENQUEUE, PAUSE, RETRY, CANCEL, CLEAR_TASKS, CLEAR_HISTORY, CLEAR_LIST, HIDE
}

internal fun JSONObject.optional(key: String): String? = if (isNull(key)) null else getString(key)
internal fun JSONArray.strings(): List<String> = List(length(), ::getString)
internal fun <T> JSONArray.values(read: (JSONObject) -> T): List<T> = List(length()) { read(getJSONObject(it)) }
internal fun <T> Collection<T>.pack(write: (T) -> JSONObject): JSONArray = JSONArray().also { array -> forEach { array.put(write(it)) } }

internal fun encodeConnection(value: CameraConnection) = JSONObject().apply {
    put("mode", value.mode.name); put("host", value.host); put("port", value.port)
    put("ssid", value.ssid); put("password", value.password); put("security", value.security.name)
    put("make", value.make.name); put("bssid", value.bssid)
    value.sonyAccess?.let {
        put("user", it.user); put("access", it.password); put("fingerprint", it.cameraKey.removePrefix("sony:ssh:"))
    }
}

internal fun decodeConnection(data: JSONObject) = with(data) {
    val access = optional("user")?.let { SonyAccess(it, getString("access"), getString("fingerprint")) }
    CameraConnection(CameraMode.valueOf(getString("mode")), getString("host"), getInt("port"), getString("ssid"), getString("password"),
        CameraWifiSecurity.valueOf(getString("security")), access, CameraMake.valueOf(getString("make")), optional("bssid"))
}

internal fun encodeDevice(camera: BleCamera) = JSONObject().apply {
    put("address", camera.address); put("name", camera.name); put("classic", camera.classic); put("flags", camera.advertisementFlags)
    put("make", camera.make.name); put("available", camera.pairingAvailable); put("client", camera.advertisedClientId)
    put("background", camera.sonyBackgroundTransfer); put("powered", camera.sonyPowered)
}

internal fun decodeDevice(data: JSONObject) = with(data) {
    BleCamera(getString("address"), getString("name"), getBoolean("classic"), if (has("flags")) getInt("flags") else null,
        CameraMake.valueOf(getString("make")), getBoolean("available"), if (has("client")) getInt("client") else null,
        if (has("background")) getBoolean("background") else null, if (has("powered")) getBoolean("powered") else null)
}

internal fun encodeEndpoint(endpoint: CameraEndpoint) = JSONObject().apply {
    put("name", endpoint.name); put("host", endpoint.host); put("port", endpoint.port); put("make", endpoint.make.name)
    put("registration", endpoint.registration); put("guid", endpoint.guid); put("sonyId", endpoint.sonyId?.toString())
    put("description", endpoint.description?.toString()); put("wifiPairing", endpoint.sonyWifiPairing)
    put("wifiRejected", endpoint.sonyWifiRejected)
}

internal fun decodeEndpoint(data: JSONObject) = with(data) {
    CameraEndpoint(getString("name"), getString("host"), getInt("port"), CameraMake.valueOf(getString("make")),
        getBoolean("registration"), optional("guid"), optional("sonyId")?.let(UUID::fromString), optional("description")?.let(::URI),
        sonyWifiPairing = optBoolean("wifiPairing"), sonyWifiRejected = optBoolean("wifiRejected"))
}

internal fun encodeBle(value: BleState) = JSONObject().apply {
    put("devices", value.cameras.pack(::encodeDevice)); put("scanning", value.scanning); put("error", value.scanError)
    put("authenticated", value.authenticated); put("message", value.message); put("address", value.connectedAddress)
    put("image", value.imageTransferRequested); put("location", value.locationRequested); put("time", value.timeRequested)
    put("serial", value.serialNumber); put("model", value.modelNumber); put("history", JSONArray(value.history))
    put("name", value.cameraName); put("server", value.serverName); put("pairing", value.pairingInProgress); put("paired", value.systemPaired)
    put("classic", value.classicAddress); put("wifi", value.wifiRequested); put("requested", value.connectionRequested)
    put("client", value.clientName); put("adapter", value.adapterEnabled)
}

internal fun decodeBle(data: JSONObject) = with(data) {
    BleState(getJSONArray("devices").values(::decodeDevice), getBoolean("scanning"), getBoolean("authenticated"), getString("message"),
        getString("address"), getBoolean("image"), getBoolean("location"), getBoolean("time"), getString("serial"), getString("model"),
        getJSONArray("history").strings(), getString("name"), getString("server"), getBoolean("pairing"), getBoolean("paired"),
        getString("classic"), getBoolean("wifi"), getBoolean("requested"), getString("client"), getBoolean("adapter"), optional("error"))
}

internal fun encodeAuto(value: AutoDownloadState) = JSONObject().apply {
    put("watching", value.watching); put("message", value.message); put("when", value.lastCheckMillis)
    put("checking", value.checking); put("result", value.lastCheckResult); put("transferring", value.transferring)
}

internal fun decodeAuto(data: JSONObject) = with(data) {
    AutoDownloadState(getBoolean("watching"), getString("message"), getLong("when"), getBoolean("checking"),
        getString("result"), getBoolean("transferring"))
}

internal fun encodeLocation(value: LocationSyncState) = JSONObject().apply {
    put("running", value.running); put("message", value.message); put("accuracy", value.accuracyMetres?.toDouble()); put("sent", value.lastSentMillis)
    put("phase", value.phase.name); put("route", value.lastRoute); put("error", value.lastError)
    put("seq", value.eventSeq); put("updated", value.updatedAtMillis); put("waitingCamera", value.waitingForCamera)
}

internal fun decodeLocation(data: JSONObject) = with(data) {
    val running = getBoolean("running")
    val phase = optional("phase")?.let { runCatching { LocationSyncPhase.valueOf(it) }.getOrNull() }
        ?: if (running) LocationSyncPhase.WAITING else LocationSyncPhase.OFF
    LocationSyncState(running, getString("message"), if (!isNull("accuracy")) getDouble("accuracy").toFloat() else null, getLong("sent"),
        phase = phase, lastRoute = optional("route"), lastError = optional("error"), eventSeq = optLong("seq", 0L),
        updatedAtMillis = optLong("updated", 0L), waitingForCamera = optBoolean("waitingCamera", false))
}

internal fun encodeDay(day: CameraCaptureDay) = JSONObject().put("slot", day.slot).put("date", day.localMillis)
internal fun decodeDay(data: JSONObject) = CameraCaptureDay(data.getInt("slot"), data.getLong("date"))

internal fun encodeStatus(value: CameraState) = JSONObject().apply {
    put("connected", value.connected); put("busy", value.busy); put("cameraName", value.cameraName); put("stage", value.stage)
    put("indexed", value.indexed); put("total", value.total); put("message", value.message); put("paused", value.paused)
    put("sourceId", value.sourceId); put("generation", value.generation)
    value.prompt?.let { put("prompt", JSONObject().put("kind", it.kind.name).put("target", it.target).put("id", it.id)) }
    put("size", value.catalogBatchSize); put("hasMore", value.hasMore); put("stopped", value.catalogStopped)
    put("catalogError", value.catalogError); put("readId", value.catalogReadId); put("day", value.catalogStartDay?.let(::encodeDay))
    put("held", value.transmissionPaused); put("connecting", value.connecting); put("phase", value.connectionPhase.name)
    put("assisted", value.bluetoothAssisted); put("trail", JSONArray(value.connectionTrail.map { it.name }))
    put("brand", value.connectionMake.name); put("make", value.make.name); put("diagnostic", value.protocolDiagnostic)
    put("disconnected", value.manuallyDisconnected); put("sony", value.sonyControlConnected)
    put("pairing", value.pairingTarget?.let(::encodeDevice)); put("active", value.activeCameraId)
    put("ready", value.sonyTransferReady); put("nearby", value.sonyNearby); put("once", value.sonySelectionOnce)
    put("ptpReady", value.sonyPtpReady); put("wmu", value.nikonWmu)
    put("notifications", value.sonyNotificationsActive); put("issue", value.standbyIssue); put("mode", value.wifiMode?.name)
    put("recovering", value.recovering); put("batch", value.sonyBatch); put("last", value.lastDisconnect); put("details", value.sessionDetails)
}

internal fun decodeStatus(data: JSONObject) = with(data) {
    CameraState(connected = getBoolean("connected"), busy = getBoolean("busy"), cameraName = getString("cameraName"), stage = getString("stage"),
        indexed = getInt("indexed"), total = getInt("total"), message = optional("message"), paused = getBoolean("paused"),
        sourceId = getString("sourceId"), generation = getInt("generation"),
        prompt = optJSONObject("prompt")?.let {
            CameraConfirmation(CameraPrompt.valueOf(it.getString("kind")), it.getString("target"), it.getString("id"))
        },
        catalogBatchSize = if (has("size")) getInt("size") else null, hasMore = getBoolean("hasMore"), catalogStopped = getBoolean("stopped"),
        catalogError = optional("catalogError"), catalogReadId = getLong("readId"), catalogStartDay = optJSONObject("day")?.let(::decodeDay),
        transmissionPaused = getBoolean("held"), connecting = getBoolean("connecting"), connectionPhase = ConnectionPhase.valueOf(getString("phase")),
        bluetoothAssisted = getBoolean("assisted"), connectionTrail = getJSONArray("trail").strings().map(ConnectionPhase::valueOf),
        connectionMake = CameraMake.valueOf(getString("brand")), make = CameraMake.valueOf(getString("make")),
        protocolDiagnostic = optional("diagnostic"), sonyPtpReady = getBoolean("ptpReady"), nikonWmu = getBoolean("wmu"),
        manuallyDisconnected = getBoolean("disconnected"), sonyControlConnected = getBoolean("sony"),
        pairingTarget = optJSONObject("pairing")?.let(::decodeDevice),
        activeCameraId = optional("active"), sonyTransferReady = getBoolean("ready"),
        sonyNearby = getBoolean("nearby"), sonySelectionOnce = getBoolean("once"), sonyNotificationsActive = getBoolean("notifications"),
        standbyIssue = optional("issue"), wifiMode = optional("mode")?.let(CameraMode::valueOf), recovering = getBoolean("recovering"),
        sonyBatch = if (has("batch")) getInt("batch") else null, lastDisconnect = optional("last"), sessionDetails = optional("details"))
}

/** Service to UI only. No pending output path, object handle, durable offset or internal recovery command crosses the pipe. */
internal fun encodeTransfer(row: TransferUiState) = JSONObject().apply {
    put("id", row.id); put("asset", RecordCodec.encodeAsset(row.asset)); put("source", row.sourceId)
    put("status", row.status.name); put("message", row.message); put("channel", row.channel.name)
    put("requested", row.requestedVariant.name); put("variant", row.variant.name); put("format", row.portableFormat.name)
    put("received", row.received); put("expected", row.expectedBytes); put("batch", row.batchId)
    if (row.status == DownloadStatus.COMPLETED) row.outputUri?.let { put("output", it) }
    put("waiting", row.awaitingResume); put("clear", row.canClearHistory); put("retry", row.canRetry)
    put("confirm", row.confirmResume); put("cleanup", row.cleanupAvailable)
}

internal fun decodeTransfer(value: JSONObject) = with(value) {
    val status = DownloadStatus.valueOf(getString("status"))
    TransferUiState(getString("id"), RecordCodec.decodeAsset(getJSONObject("asset")), getString("source"), status, getString("message"),
        DownloadChannel.valueOf(getString("channel")), DownloadVariant.valueOf(getString("requested")), DownloadVariant.valueOf(getString("variant")),
        MediaFormat.valueOf(getString("format")), getLong("received"), getLong("expected"),
        optString("output").takeIf { status == DownloadStatus.COMPLETED && it.isNotBlank() }, getString("batch"),
        getBoolean("waiting"), getBoolean("clear"), getBoolean("retry"), getBoolean("confirm"), getBoolean("cleanup"))
}

/** Large lists are paged outside Binder. Commit the new view only when every page has arrived on this connection. */
internal class CameraStatusWriter {
    private var last: CameraState? = null

    suspend fun write(value: CameraState, send: suspend (JSONObject) -> Unit) {
        val previous = last
        if (value.tasks !== previous?.tasks) {
            val updates = value.tasks.withIndex().asSequence().filter { (index, task) -> previous?.tasks?.getOrNull(index) != task }
            for (page in updates.chunked(64)) {
                send(JSONObject().put("tasks", page.pack { (index, task) -> encodeTransfer(task).put("index", index) }))
            }
        }
        if (value.catalogIds !== previous?.catalogIds) {
            send(JSONObject().put("resetIds", true))
            for (page in value.catalogIds.asSequence().chunked(2048)) send(JSONObject().put("ids", JSONArray(page)))
        }
        if (value.catalogDates !== previous?.catalogDates) {
            send(JSONObject().put("resetDays", true))
            for (page in value.catalogDates.chunked(512)) send(JSONObject().put("days", page.pack(::encodeDay)))
        }
        send(JSONObject().put("state", encodeStatus(value)).put("count", value.tasks.size))
        last = value
    }
}

internal class CameraStatusReader {
    private var current = CameraState()
    private var tasks: MutableList<TransferUiState>? = null
    private var ids: MutableSet<String>? = null
    private var dates: MutableList<CameraCaptureDay>? = null

    fun apply(packet: JSONObject): CameraState? {
        packet.optJSONArray("tasks")?.let { entries ->
            val list = tasks ?: current.tasks.toMutableList().also { tasks = it }
            repeat(entries.length()) {
                val entry = entries.getJSONObject(it)
                val index = entry.getInt("index")
                val task = decodeTransfer(entry)
                if (index == list.size) list.add(task) else list[index] = task
            }
        }
        if (packet.has("resetIds")) ids = linkedSetOf()
        if (packet.has("resetDays")) dates = mutableListOf()
        packet.optJSONArray("ids")?.let { checkNotNull(ids).addAll(it.strings()) }
        packet.optJSONArray("days")?.let { checkNotNull(dates).addAll(it.values(::decodeDay)) }
        val value = packet.optJSONObject("state") ?: return null
        val count = packet.getInt("count")
        val list = tasks ?: current.tasks
        check(count in 0..list.size)
        current = decodeStatus(value).copy(tasks = if (list.size == count) list else list.take(count),
            catalogIds = ids ?: current.catalogIds, catalogDates = dates ?: current.catalogDates)
        tasks = null
        ids = null
        dates = null
        return current
    }
}
