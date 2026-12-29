package org.prooftray.app.camera

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import java.util.UUID

/** Normalize Android's legacy and API 33 attribute APIs. Each vendor owns its request queue and link lifecycle. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
internal abstract class GattAttributeCallback : BluetoothGattCallback() {
    protected abstract fun received(gatt: BluetoothGatt, attribute: Any, write: Boolean, status: Int, value: ByteArray)
    protected abstract fun changed(gatt: BluetoothGatt, item: BluetoothGattCharacteristic, value: ByteArray)

    @Deprecated("Android 12 and earlier supply the result on the characteristic")
    final override fun onCharacteristicRead(gatt: BluetoothGatt, item: BluetoothGattCharacteristic, status: Int) =
        received(gatt, item, false, status, item.value ?: byteArrayOf())
    final override fun onCharacteristicRead(gatt: BluetoothGatt, item: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
        received(gatt, item, false, status, value)
    final override fun onCharacteristicWrite(gatt: BluetoothGatt, item: BluetoothGattCharacteristic, status: Int) =
        received(gatt, item, true, status, byteArrayOf())
    final override fun onDescriptorWrite(gatt: BluetoothGatt, item: BluetoothGattDescriptor, status: Int) =
        received(gatt, item, true, status, byteArrayOf())

    @Deprecated("Android 12 and earlier supply the notification on the characteristic")
    final override fun onCharacteristicChanged(gatt: BluetoothGatt, item: BluetoothGattCharacteristic) {
        item.value?.let { changed(gatt, item, it) }
    }
    final override fun onCharacteristicChanged(gatt: BluetoothGatt, item: BluetoothGattCharacteristic, value: ByteArray) = changed(gatt, item, value)

    protected fun BluetoothGatt.submitValue(item: BluetoothGattCharacteristic, value: ByteArray, type: Int): Boolean {
        if (Build.VERSION.SDK_INT >= 33) return writeCharacteristic(item, value, type) == BluetoothStatusCodes.SUCCESS
        item.writeType = type
        item.value = value
        return writeCharacteristic(item)
    }

    protected fun BluetoothGatt.submitSubscription(descriptor: BluetoothGattDescriptor, value: ByteArray, enable: Boolean): Boolean {
        if (!setCharacteristicNotification(descriptor.characteristic, enable)) return false
        if (Build.VERSION.SDK_INT >= 33) return writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        descriptor.value = value
        return writeDescriptor(descriptor)
    }

    protected companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
