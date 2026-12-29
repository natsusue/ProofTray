package org.prooftray.app.camera.nikon

import kotlinx.coroutines.CancellationException
import org.prooftray.app.camera.BleState
import org.prooftray.app.domain.BluetoothRole

/** One radio handoff. Both mode-changing writes must target the exact GATT session which supplied the configuration. */
internal class NikonClassicControl(
    val link: NikonGattSession, val snapshot: BleState, private val features: Int, preference: BluetoothRole,
    private val current: () -> Boolean
) {
    val releaseControl = needsBluetoothHandoff(snapshot.modelNumber)
    val cooperative = features and (1 shl 13) != 0
    val role = when {
        preference != BluetoothRole.AUTOMATIC -> preference
        cooperative -> BluetoothRole.WAIT_FOR_CAMERA
        else -> BluetoothRole.CONNECT_TO_CAMERA
    }
    private var requested = false

    suspend fun request(selected: () -> Boolean): Int {
        fun allowed() = current() && selected()
        check(!requested)
        check(features == 0 || features and (1 shl 5) != 0) { "相机未报告蓝牙图片传输能力" }
        if (!allowed()) throw CancellationException("蓝牙控制会话已更换")
        link.acknowledgeConnectionRequest(::allowed)
        if (link.readable("2001")) link.read("2001")
        val configuration = link.read("2004")
        val maximum = try { nikonSppLength(configuration) } finally { configuration.fill(0) }
        if (!allowed()) throw CancellationException("读取经典蓝牙配置时控制会话已更换")
        requested = link.write("2005", byteArrayOf(2), endsControlLink = releaseControl, allowed = ::allowed)
        if (!requested) throw CancellationException("正在配对或使用 Wi-Fi，蓝牙数据传输暂候")
        return maximum
    }

    suspend fun release() {
        if (!requested || releaseControl || features and (1 shl 10) == 0 || !current()) return
        requested = false
        link.write("2005", byteArrayOf(0x80.toByte()), allowed = current)
    }
}
