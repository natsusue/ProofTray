package org.prooftray.app.camera

import java.util.UUID
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat
import org.prooftray.app.domain.PhotoAsset

enum class CameraMode { AP, STA }
enum class CameraMake { NIKON, SONY, OTHER }

internal fun ptpCameraMake(manufacturer: String, vendor: Int): CameraMake = when {
    manufacturer.trim().startsWith("Sony", true) -> CameraMake.SONY
    manufacturer.trim().startsWith("Nikon", true) -> CameraMake.NIKON
    vendor == 17 -> CameraMake.SONY
    vendor == 10 -> CameraMake.NIKON
    else -> CameraMake.OTHER
}

enum class ConnectionPhase { IDLE, BLUETOOTH, CAMERA_WIFI, PHONE_WIFI, PTP, READY, DISCONNECTING, FAILED }
enum class CameraPrompt { NIKON_RESET_BOND, NIKON_BLUETOOTH_SETTINGS, NIKON_STATION, SONY_WIFI_PAIRING, SONY_WIFI_REPAIR, SONY_HOTSPOT }
data class CameraConfirmation(val kind: CameraPrompt, val target: String, val id: String = UUID.randomUUID().toString()) {
    override fun toString(): String = "CameraConfirmation(kind=$kind)"
}

data class CameraConnection(
    val mode: CameraMode = CameraMode.AP, val host: String = "", val port: Int = 15740, val ssid: String = "", val password: String = "",
    val security: CameraWifiSecurity = if (password.isEmpty()) CameraWifiSecurity.OPEN else CameraWifiSecurity.WPA2,
    val sonyAccess: SonyAccess? = null, val make: CameraMake = if (sonyAccess == null) CameraMake.OTHER else CameraMake.SONY,
    val bssid: String? = null
) {
    val sonyCamera: Boolean get() = make == CameraMake.SONY
    fun station(endpoints: List<CameraEndpoint>): CameraEndpoint? = if (mode == CameraMode.STA) endpoints.singleOrNull {
        (make == CameraMake.OTHER || it.make == make) && it.host == host.trim() && it.port == port
    } else null

    fun needsSonyControl(sonySelected: Boolean, station: CameraEndpoint? = null) =
        sonySelected && make != CameraMake.NIKON && station?.make != CameraMake.NIKON && sonyAccess == null && station?.sonyWifiPairing != true
    override fun toString(): String = "CameraConnection(mode=$mode, port=$port, security=$security)"
}
data class CameraState(
    val connected: Boolean = false, val busy: Boolean = false, val cameraName: String = "",
    val stage: String = "相机未连接", val indexed: Int = 0, val total: Int = 0,
    val message: String? = null, val tasks: List<CameraDownload> = emptyList(), val paused: Boolean = false,
    val sourceId: String = "", val generation: Int = 0,
    val catalogBatchSize: Int? = CatalogBatchSize.DEFAULT, val hasMore: Boolean = false, val catalogIds: Set<String> = emptySet(),
    val catalogStopped: Boolean = false, val catalogError: String? = null, val catalogReadId: Long = 0,
    val catalogDates: List<SonyCaptureDay> = emptyList(), val catalogStartDay: SonyCaptureDay? = null, val transmissionPaused: Boolean = false,
    val connecting: Boolean = false, val connectionPhase: ConnectionPhase = ConnectionPhase.IDLE, val bluetoothAssisted: Boolean = false,
    val connectionTrail: List<ConnectionPhase> = emptyList(), val connectionMake: CameraMake = CameraMake.OTHER,
    val make: CameraMake = CameraMake.OTHER, val protocolDiagnostic: String? = null, val manuallyDisconnected: Boolean = false,
    val sonyControlConnected: Boolean = false, val pairingTarget: BleCamera? = null, val activeCameraId: String? = null,
    val sonyTransferReady: Boolean = false, val sonyNearby: Boolean = false,
    val sonySelectionOnce: Boolean = false, val sonyNotificationsActive: Boolean = false, val standbyIssue: String? = null,
    val wifiMode: CameraMode? = null, val recovering: Boolean = false, val sonyBatch: Int? = null,
    val lastDisconnect: String? = null, val sessionDetails: String? = null, val sonyPtpReady: Boolean = false,
    val nikonWmu: Boolean = false, val prompt: CameraConfirmation? = null
) {
    val selectionOffered: Boolean get() = sonyTransferReady || sonyPtpReady
    val canConnect: Boolean get() = !connecting
    val readingCatalog: Boolean get() = connected && !connecting && busy
    val canAutoLoadCatalog: Boolean get() = connected && !connecting && !busy && hasMore && !catalogStopped && catalogError == null
}
data class RemotePhoto(val asset: PhotoAsset, val handle: Long, val storage: Long, val cameraIdentity: String, val captured: String,
                       val selectionStamp: Long? = null, val volume: String? = null, val catalogVersion: Int? = null)
enum class DownloadStatus { QUEUED, RUNNING, WAITING, COMPLETED, CANCELLED }
enum class DownloadChannel { WIFI, BLUETOOTH }
data class CameraDownload(
    val id: String, val photo: RemotePhoto, val status: DownloadStatus = DownloadStatus.QUEUED,
    val received: Long = 0, val outputUri: String? = null, val message: String = "等待导入",
    val variant: DownloadVariant = DownloadVariant.ORIGINAL, val automatic: Boolean = false, val payloadBytes: Long = 0,
    val channel: DownloadChannel = DownloadChannel.WIFI, val outputStamp: String? = null, val preparedBytes: Long = 0,
    val resumeOnConnect: Boolean = false, val cancelRequested: Boolean = false, val protectedOutput: Boolean = false,
    val portableFormat: MediaFormat = MediaFormat.JPEG, val syncedBytes: Long = received, val requestedVariant: DownloadVariant = variant,
    val batchId: String = id, val confirmResume: Boolean = false
) {
    val expectedBytes: Long get() = if (variant == DownloadVariant.ORIGINAL) photo.asset.sizeBytes else payloadBytes
    val pending: Boolean get() = status == DownloadStatus.QUEUED || status == DownloadStatus.RUNNING || status == DownloadStatus.WAITING
    val awaitingResume: Boolean get() = status == DownloadStatus.WAITING && !protectedOutput &&
        (confirmResume || resumeOnConnect || preparedBytes > 0L || (photo.selectionStamp != null && !photo.cameraIdentity.startsWith("session:")))
    val canClearHistory: Boolean get() = status == DownloadStatus.COMPLETED ||
        (status in setOf(DownloadStatus.WAITING, DownloadStatus.CANCELLED) && outputUri == null && !awaitingResume && !protectedOutput)
}

data class AutoDownloadState(
    val watching: Boolean = false, val message: String = "自动导入未开启", val lastCheckMillis: Long = 0,
    val checking: Boolean = false, val lastCheckResult: String = "", val transferring: Boolean = false
)
