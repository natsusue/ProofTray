package org.prooftray.app.camera.sony

import android.content.SharedPreferences
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The same initiator UUID owns the Android registration and the per-camera Wi-Fi acceptance record. */
internal class SonyIdentity(private val preferences: SharedPreferences, val ptpGuid: () -> UUID) {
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
}
