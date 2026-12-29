package org.prooftray.app.camera

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.prooftray.app.camera.nikon.NikonIdentity
import org.prooftray.app.camera.sony.SonyIdentity

internal fun ptpClientGuid(identity: UUID, order: ByteOrder = ByteOrder.BIG_ENDIAN): ByteArray =
    ByteBuffer.allocate(16).order(order).putLong(identity.mostSignificantBits).putLong(identity.leastSignificantBits).array()

/** Host identities that cameras remember across connections; losing them forces the user to pair again. */
internal class CameraIdentityStore(context: Context) {
    private val preferences = context.getSharedPreferences("camera-identity", Context.MODE_PRIVATE)

    val nikon = NikonIdentity(preferences, ::ptpGuid)
    val sony = SonyIdentity(preferences, ::ptpGuid)

    @Synchronized
    fun ptpGuid(): UUID = preferences.getString("ptpGuid", null)?.let(UUID::fromString)
        ?: UUID.randomUUID().also { preferences.edit().putString("ptpGuid", it.toString()).apply() }
}
