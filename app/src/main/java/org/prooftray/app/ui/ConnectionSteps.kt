package org.prooftray.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraState
import org.prooftray.app.camera.ConnectionPhase

private val phases = listOf(ConnectionPhase.BLUETOOTH to "蓝牙", ConnectionPhase.CAMERA_WIFI to "相机 Wi-Fi",
    ConnectionPhase.PHONE_WIFI to "手机 Wi-Fi", ConnectionPhase.PTP to "会话")

internal enum class StepStatus(val label: String) {
    PENDING("待连接"), ACTIVE("进行中"), DONE("已完成"), FAILED("未完成"), SKIPPED("跳过")
}

internal fun CameraState.stepStatus(step: ConnectionPhase): StepStatus {
    val current = connectionTrail.lastOrNull() ?: return StepStatus.PENDING
    if (step == current && connectionPhase == ConnectionPhase.FAILED) return StepStatus.FAILED
    if (step == current && connecting) return StepStatus.ACTIVE
    if (pairingTarget != null && step != ConnectionPhase.BLUETOOTH) return StepStatus.SKIPPED
    val passed = phases.indexOfFirst { it.first == step } <= phases.indexOfFirst { it.first == current }
    return when {
        step in connectionTrail && (passed || connected) -> StepStatus.DONE
        passed || connected -> StepStatus.SKIPPED
        else -> StepStatus.PENDING
    }
}

@Composable
internal fun ConnectionSteps(camera: CameraState) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        phases.forEach { (phase, label) ->
            val status = camera.stepStatus(phase)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelMedium)
                Text(status.label, style = MaterialTheme.typography.labelSmall, color = when (status) {
                    StepStatus.FAILED -> MaterialTheme.colorScheme.error
                    StepStatus.ACTIVE, StepStatus.DONE -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                })
            }
        }
    }
}

@Composable
internal fun ConnectionTroubleshooting(make: CameraMake) {
    val steps = when (make) {
        CameraMake.SONY -> listOf("在机身打开智能手机连接，确认已允许本手机配对。", "断开其他手机或 Creators’ App 的连接。", "手动连接时核对热点和机身访问认证信息。")
        CameraMake.NIKON -> listOf("在机身开启智能设备连接，核对蓝牙配对状态。", "关闭其他手机上的 SnapBridge 连接。", "按手机系统提示加入相机热点，并保持机身唤醒。")
        CameraMake.OTHER -> listOf("保持相机唤醒并开启传图功能。", "确认手机已加入相机热点或同一局域网，再核对相机地址。")
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("连接排查", style = MaterialTheme.typography.titleSmall)
        steps.forEachIndexed { i, step -> Text("${i + 1}. $step", style = MaterialTheme.typography.bodySmall) }
    }
}
