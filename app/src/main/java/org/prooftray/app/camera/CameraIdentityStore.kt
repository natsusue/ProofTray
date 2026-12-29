package org.prooftray.app.camera

import android.content.Context
import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Sony encodes each 64-bit GUID word little-endian. Nikon uses the UUID's network byte order. */
internal fun ptpClientGuid(identity: UUID, make: CameraMake): ByteArray {
    val order = if (make == CameraMake.SONY) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
    return ByteBuffer.allocate(16).order(order).putLong(identity.mostSignificantBits).putLong(identity.leastSignificantBits).array()
}

/** Host identities that cameras remember across connections; losing them forces the user to pair again. */
internal class CameraIdentityStore(context: Context) {
    private val preferences = context.getSharedPreferences("camera-identity", Context.MODE_PRIVATE)

    @Synchronized
    fun ptpGuid(): UUID = preferences.getString("ptpGuid", null)?.let(UUID::fromString)
        ?: UUID.randomUUID().also { preferences.edit().putString("ptpGuid", it.toString()).apply() }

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

    private val rejected = MutableStateFlow<Set<String>>(emptySet())
    val rejectedSonyWifi = rejected.asStateFlow()

    @Synchronized fun sonyWifiRegistration(device: UUID): SonyWifiRegistration {
        val key = sonyWifiKey(device)
        return when {
            key in rejected.value -> SonyWifiRegistration.REJECTED
            preferences.getString(key, null) == ptpGuid().toString() -> SonyWifiRegistration.REGISTERED
            else -> SonyWifiRegistration.UNKNOWN
        }
    }

    @Synchronized fun setSonyWifiRegistered(device: UUID, registered: Boolean) {
        val key = sonyWifiKey(device)
        val initiator = ptpGuid().toString()
        if (registered) {
            preferences.edit().putString(key, initiator).apply()
            rejected.value -= key
        } else {
            if (preferences.getString(key, null) == initiator) preferences.edit().putString(key, "").apply()
            // Keep only candidate IDs in the service. Labels and addresses must come from live discovery.
            val candidates = rejected.value
            if (key !in candidates) {
                rejected.value = if (candidates.size < 100) candidates + key else candidates - candidates.first() + key
            }
        }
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
