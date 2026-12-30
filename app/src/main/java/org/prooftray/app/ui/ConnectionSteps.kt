package org.prooftray.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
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
    val colors = MaterialTheme.colorScheme
    val statuses = phases.map { (phase, _) -> camera.stepStatus(phase) }
    fun trackColor(end: Int): Color = when {
        end !in 1..statuses.lastIndex -> Color.Transparent
        statuses[end] == StepStatus.DONE || statuses[end] == StepStatus.ACTIVE -> colors.primary
        else -> colors.outlineVariant
    }
    Surface(shape = MaterialTheme.shapes.medium, color = colors.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 16.dp)) {
            phases.forEachIndexed { index, (_, label) ->
                val status = statuses[index]
                val captionColor = when (status) {
                    StepStatus.FAILED -> colors.error
                    StepStatus.ACTIVE, StepStatus.DONE -> colors.primary
                    else -> colors.onSurfaceVariant
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val track = Modifier.weight(1f).height(1.5.dp)
                        Spacer(track.background(trackColor(index)))
                        ConnectionNode(status)
                        Spacer(track.background(trackColor(index + 1)))
                    }
                    Text(label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
                    Text(status.label, style = MaterialTheme.typography.labelSmall, color = captionColor)
                }
            }
        }
    }
}

@Composable
private fun ConnectionNode(status: StepStatus) {
    val colors = MaterialTheme.colorScheme
    val node = Modifier.size(18.dp)
    when (status) {
        StepStatus.DONE -> Box(node.background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            AppIcon(AppGlyph.CHECK, modifier = Modifier.size(11.dp), tint = colors.onPrimary)
        }
        StepStatus.ACTIVE -> Box(node.border(2.dp, colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(6.dp).background(colors.primary, CircleShape))
        }
        StepStatus.FAILED -> Box(node.background(colors.error, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(6.dp).background(colors.onError, CircleShape))
        }
        StepStatus.PENDING, StepStatus.SKIPPED -> Box(node.border(1.5.dp, colors.outline, CircleShape))
    }
}

@Composable
internal fun ConnectionTroubleshooting(make: CameraMake) {
    val steps = when (make) {
        CameraMake.SONY -> listOf("在机身打开智能手机连接，确认已允许本手机配对。", "断开其他手机或 Creators’ App 的连接。", "手动连接时核对热点和机身访问认证信息。")
        CameraMake.NIKON -> listOf("在机身开启智能设备连接，核对蓝牙配对状态。", "关闭其他手机上的 SnapBridge 连接。", "按手机系统提示加入相机热点，并保持机身唤醒。")
        CameraMake.OTHER -> listOf("保持相机唤醒并开启传图功能。", "确认手机已加入相机热点或同一局域网，再核对相机地址。")
    }
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppIcon(AppGlyph.INFO, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("连接排查", style = MaterialTheme.typography.titleSmall)
            }
            steps.forEachIndexed { index, step ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${index + 1}.", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(step, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
