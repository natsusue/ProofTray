package org.prooftray.app.camera.nikon

import android.content.SharedPreferences
import android.util.Base64
import java.security.SecureRandom
import java.util.UUID
import org.prooftray.app.camera.CameraConnection
import org.prooftray.app.camera.CameraEndpoint
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraMode

/** Bluetooth, hotspot and registered station identities deliberately use different stored values. */
internal class NikonIdentity(private val preferences: SharedPreferences, private val ptpGuid: () -> UUID) {
    @Synchronized fun initiator(connection: CameraConnection): UUID {
        if (connection.make != CameraMake.NIKON) return ptpGuid()
        if (connection.mode == CameraMode.AP) return UUID.fromString("00112233-4455-6677-8899-aabbccddeeff")
        val saved = preferences.getString("stationGuid", null)
        if (saved != null) return UUID.fromString(saved)
        // Reuse a previous release's registered identity when separating Bonjour from the AP initiator.
        val identity = preferences.getString("ptpGuid", null)?.let(UUID::fromString) ?: UUID.randomUUID()
        preferences.edit().putString("stationGuid", identity.toString()).apply()
        return identity
    }

    fun registered(endpoint: CameraEndpoint): Boolean {
        val known = preferences.getString("station.guid.${endpoint.name}", null) ?: return false
        return endpoint.guid == null || known == endpoint.guid
    }

    fun stationSerial(endpoint: CameraEndpoint): String? = if (registered(endpoint)) {
        preferences.getString("station.serial.${endpoint.name}", null)
    } else null

    fun register(endpoint: CameraEndpoint, serial: String?) {
        val guid = requireNotNull(endpoint.guid) { "未收到尼康机身的局域网标识" }
        preferences.edit().putString("station.guid.${endpoint.name}", guid)
            .putString("station.serial.${endpoint.name}", serial).apply()
    }

    /** The Nikon BLE client identity, or null before the first pairing. */
    fun bleIdentity(): ByteArray? = preferences.getString("bleIdentity", null)?.let { encoded ->
        Base64.decode(encoded, Base64.DEFAULT).also { check(it.size == 8) { "蓝牙身份记录无效" } }
    }

    @Synchronized
    fun bleIdentityOrCreate(): ByteArray = bleIdentity() ?: ByteArray(8).also {
        SecureRandom().nextBytes(it)
        it[0] = 1
        preferences.edit().putString("bleIdentity", Base64.encodeToString(it, Base64.NO_WRAP)).apply()
    }
}
