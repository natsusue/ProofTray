package org.prooftray.app.camera

import org.prooftray.app.domain.AppSettings

internal fun AppSettings.keepWifiInBackground(make: CameraMake, mode: CameraMode?): Boolean = when {
    make == CameraMake.SONY -> keepSonyWifi
    make == CameraMake.NIKON && mode == CameraMode.AP -> keepNikonHotspot
    else -> true
}

internal fun wifiHasPriority(requested: Boolean, connecting: Boolean, connected: Boolean): Boolean = requested || connecting || connected

internal fun bluetoothDataReady(authenticated: Boolean, systemPaired: Boolean, pairing: Boolean): Boolean =
    authenticated && systemPaired && !pairing

internal val BleState.dataReady: Boolean get() = bluetoothDataReady(authenticated, systemPaired, pairingInProgress)
