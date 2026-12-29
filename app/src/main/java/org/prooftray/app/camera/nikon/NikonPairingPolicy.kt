package org.prooftray.app.camera.nikon

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.prooftray.app.camera.BleState
import org.prooftray.app.camera.cameraBluetoothName
import org.prooftray.app.domain.AppSettings
import org.prooftray.app.domain.AutoDownloadKind

/** Standard ATT errors returned by an attribute operation, not connection reasons or Android's generic GATT 133/257 errors. */
internal fun isNikonAttributeRejection(status: Int): Boolean = status in 0x01..0x13

// Identified camera prefixes for the mandatory first-pair clock initialization in the local protocol reference.
private val pairingClockModels = setOf("D850", "D500", "D7500", "D5600", "D3400", "A900", "A300", "B700", "B500",
    "W300", "W300s", "W100", "P1000", "P1100")

internal fun shouldSyncNikonPairingClock(serverName: String, requested: Boolean): Boolean =
    requested || cameraBluetoothName(serverName).substringBefore('_') in pairingClockModels

/** Missing feature data is unknown. A present all-zero report is a negative capability. */
internal fun nikonFeatures(data: ByteArray): Int? =
    if (data.size < 4) null else ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).int

internal fun nikonWifiSupported(features: Int): Boolean = features and (1 shl 4) != 0

/** Value 2 disallows remote shooting, not photo import. */
internal fun nikonPowerReported(data: ByteArray): Boolean = data.isNotEmpty() && data[0].toInt() in 0..3

internal fun needsNikonControlAfterBond(verified: BleState, settings: AppSettings): Boolean =
    verified.connectionRequested || verified.imageTransferRequested || verified.wifiRequested ||
        (settings.autoDownload && settings.autoKind == AutoDownloadKind.CAMERA_JPEG) ||
        settings.locationSync || (settings.requestedTimeSync && verified.timeRequested)
