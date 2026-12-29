package org.prooftray.app.domain

import java.util.UUID
import org.prooftray.app.camera.CameraMake

enum class PowerProfile(val pollSeconds: Int, val locationSeconds: Int) { SAVER(60, 120), BALANCED(30, 60), RESPONSIVE(10, 30) }
enum class BluetoothRole { AUTOMATIC, CONNECT_TO_CAMERA, WAIT_FOR_CAMERA }

/** Selection notifications and phone imports are independent options on each paired Sony body. */
data class SonyImportOptions(
    val notifications: Boolean = false, val difference: Boolean = false,
    val phoneSize: DownloadVariant = DownloadVariant.CAMERA_JPEG,
    val differenceSize: DownloadVariant = DownloadVariant.CAMERA_JPEG,
    val formats: Set<MediaFormat> = setOf(MediaFormat.JPEG, MediaFormat.HEIF, MediaFormat.RAW)
) {
    init {
        require(phoneSize != DownloadVariant.CAMERA_JPEG_8MP && differenceSize != DownloadVariant.CAMERA_JPEG_8MP)
        require(formats.isNotEmpty() && formats.all { it == MediaFormat.RAW || it == MediaFormat.JPEG || it == MediaFormat.HEIF })
    }
}

data class SavedCamera(
    val id: String = UUID.randomUUID().toString(), val make: CameraMake, val name: String, val controlAddress: String,
    val transferAddress: String = "", val serial: String = "", val alias: String = "", val lastConnectedAt: Long? = null,
    val wifiSourceId: String = "", val sonyImports: SonyImportOptions = SonyImportOptions(), val nikonWifiSupported: Boolean? = null
) {
    /** An address set manually for a single Nikon channel still needs the first pairing exchange. */
    val hasScanRegistration: Boolean get() = controlAddress.isNotBlank() &&
        (make == CameraMake.SONY || (make == CameraMake.NIKON && transferAddress.isNotBlank()))

    val displayName: String get() = alias.ifBlank { name }.ifBlank {
        when (make) {
            CameraMake.NIKON -> "尼康相机"
            CameraMake.SONY -> "索尼相机"
            CameraMake.OTHER -> "相机"
        }
    }
}

data class AppSettings(
    val manualVariant: DownloadVariant = DownloadVariant.ORIGINAL,
    val autoDownload: Boolean = false, val autoKind: AutoDownloadKind = AutoDownloadKind.CAMERA_JPEG,
    val powerProfile: PowerProfile = PowerProfile.BALANCED, val locationSync: Boolean = false, val pairingTimeSync: Boolean = false,
    val requestedTimeSync: Boolean = true,
    val bluetoothRole: BluetoothRole = BluetoothRole.AUTOMATIC, val exportPreferences: ExportPreferences = ExportPreferences(),
    val cameras: List<SavedCamera> = emptyList(), val selectedCameraId: String? = null, val lastExportDirectory: String? = null,
    val viewerAutoAdvance: Boolean = false, val nikonAuto8Mp: Boolean = false, val nikonStationLocation: Boolean = false,
    val keepSonyWifi: Boolean = false, val keepNikonHotspot: Boolean = false, val nikonHotspotImport: Boolean = false
) {
    val selectedCamera: SavedCamera? get() = cameras.firstOrNull { it.id == selectedCameraId }
    private val nikon: SavedCamera? get() = selectedCamera?.takeIf { it.make == CameraMake.NIKON }
    private val sony: SavedCamera? get() = selectedCamera?.takeIf { it.make == CameraMake.SONY }
    val controlAddress: String get() = nikon?.controlAddress.orEmpty()
    val controlName: String get() = nikon?.name.orEmpty()
    val transferAddress: String get() = nikon?.transferAddress.orEmpty()
    val controlSerial: String get() = nikon?.serial.orEmpty()
    val sonySelected: Boolean get() = sony != null
    val sonyAddress: String get() = sony?.controlAddress.orEmpty()
    val selectedAddress: String get() = selectedCamera?.controlAddress.orEmpty()
    val selectedName: String get() = selectedCamera?.displayName.orEmpty()
    val sonyOptions: SonyImportOptions get() = sony?.sonyImports ?: SonyImportOptions()
    val effectiveManualVariant: DownloadVariant get() = sony?.sonyImports?.phoneSize ?: manualVariant
    val automaticEnabled: Boolean get() = if (sony != null) sonyTransferNotifications || sonyDifferenceEnabled
        else autoDownload && autoKind != AutoDownloadKind.SONY_SELECTED
    val sonyTransferNotifications: Boolean get() = sony?.sonyImports?.notifications == true
    val sonyDifferenceEnabled: Boolean get() = sony?.sonyImports?.difference == true

    fun updateSonyImports(cameraId: String, change: (SonyImportOptions) -> SonyImportOptions): AppSettings {
        val camera = sony?.takeIf { it.id == cameraId } ?: return this
        return withCamera(camera.copy(sonyImports = change(camera.sonyImports)))
    }

    fun withCamera(camera: SavedCamera): AppSettings {
        val updated = if (cameras.any { it.id == camera.id }) cameras.map { if (it.id == camera.id) camera else it } else cameras + camera
        return copy(cameras = updated, selectedCameraId = camera.id)
    }
}
