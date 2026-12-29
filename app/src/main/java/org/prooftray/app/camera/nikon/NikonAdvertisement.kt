package org.prooftray.app.camera.nikon

import org.prooftray.app.camera.BleCamera

internal data class NikonAdvertisement(val clientId: Int, val flags: Int)

// The first four identity bytes are sent in the same order in the manufacturer record and the LSS handshake.
internal fun nikonClientId(bytes: ByteArray): Int = java.nio.ByteBuffer.wrap(bytes).int

internal fun nikonAdvertisement(payloads: List<ByteArray>): NikonAdvertisement? = payloads.filter { it.size >= 5 }
    .map { NikonAdvertisement(nikonClientId(it), it[4].toInt() and 255) }.distinct().singleOrNull()

internal fun advertisementHasTransfers(flags: Int?): Boolean = flags != null && flags and 2 != 0

internal fun advertisementNeedsWake(flags: Int?): Boolean = flags != null && flags and 1 != 0 && flags and 8 == 0

internal val BleCamera.needsWakeConnection: Boolean get() = advertisementNeedsWake(advertisementFlags)
