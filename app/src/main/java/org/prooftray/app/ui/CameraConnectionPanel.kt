package org.prooftray.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.prooftray.app.camera.CameraConfirmation
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraPrompt
import org.prooftray.app.camera.CameraState
import org.prooftray.app.camera.ConnectionPhase

internal fun CameraConnectionSummary.statusTone(camera: CameraState): StatusTone = when {
    camera.connectionPhase == ConnectionPhase.FAILED && !busy && !camera.connected -> StatusTone.ERROR
    camera.connected || bluetoothReady -> StatusTone.ACCENT
    else -> StatusTone.NEUTRAL
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CameraStatusCard(state: LibraryUiState, actions: LibraryActions, onOpen: (CameraPanel?) -> Unit) {
    val summary = cameraConnectionSummary(state)
    val camera = state.camera
    val name = state.connectionCameraName.ifBlank { "相机" }
    val primary = cameraPrimaryAction(state, summary)
    Surface(onClick = { onOpen(null) }, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val canSelect = state.settings.cameras.isNotEmpty()
                Column(Modifier.weight(1f).clickable(enabled = canSelect, onClickLabel = "查看我的相机") {
                    onOpen(CameraPanel.DEVICES)
                }.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (canSelect) AppIcon(AppGlyph.CHEVRON_DOWN)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        StatusPill(if (camera.connected) "已连接" else summary.title, summary.statusTone(camera), dot = true)
                        if (state.settings.locationSync) {
                            val loc = locationSyncPresentation(true, state.location)
                            StatusPill(loc.cardBadge, loc.tone, dot = true)
                        }
                    }
                }
                if (camera.connected) {
                    if (!camera.readingCatalog) IconButton(onClick = actions.onRefreshCamera, enabled = !camera.busy && !camera.connecting) {
                        AppIcon(AppGlyph.REFRESH, "刷新相机照片")
                    }
                    TextButton(onClick = actions.onDisconnectWifi, enabled = !camera.connecting) { Text("断开 Wi-Fi") }
                } else IconButton(onClick = { onOpen(null) }) { AppIcon(AppGlyph.FORWARD, "相机连接") }
            }
            if (!camera.connected) {
                if (summary.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (primary.action != CameraAction.NONE) TextButton(onClick = {
                    performCameraAction(primary.action, actions, { onOpen(null) }, { onOpen(it) })
                }) { Text(primary.label) }
            }
            if (camera.readingCatalog || (camera.catalogStopped && camera.hasMore)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (camera.total < 0) "已读取 ${camera.indexed} 张" else "已读取 ${camera.indexed} / ${camera.total}",
                        Modifier.weight(1f), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
                    if (camera.readingCatalog) TextButton(onClick = actions.onStopCatalogRead, enabled = !camera.catalogStopped) {
                        Text(if (camera.catalogStopped) "正在停止" else "停止读取")
                    } else TextButton(onClick = actions.onLoadMoreCamera) { Text("继续加载") }
                }
                val bar = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape)
                if (camera.total > 0) {
                    LinearProgressIndicator(progress = { (camera.indexed.toFloat() / camera.total).coerceIn(0f, 1f) }, modifier = bar)
                } else if (camera.readingCatalog) {
                    LinearProgressIndicator(modifier = bar)
                }
            }
        }
    }
}

@Composable
internal fun CameraConnectionPage(
    state: LibraryUiState, actions: LibraryActions, panel: CameraPanel?, showNotices: Boolean, onNoticeAction: (UiNotice) -> Unit,
    onBrowse: () -> Unit, onRegister: () -> Unit, onDismiss: () -> Unit
) {
    NoticeSurface(state, actions, showNotices, onNoticeAction) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) { AppIcon(AppGlyph.BACK, "返回") }
                Text("相机连接", style = MaterialTheme.typography.titleLarge)
            }
            LibraryErrorNotice(state, actions)
            CameraScreen(state, actions, onBrowse, onRegister, Modifier.weight(1f), panel)
        }
    }
}

@Composable
internal fun LibraryErrorNotice(state: LibraryUiState, actions: LibraryActions) {
    state.errorMessage?.let { message ->
        ErrorNotice(message, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (state.errorNeedsSettings) TextButton(onClick = actions.onOpenAppSettings) { Text("去设置") }
            IconButton(onClick = actions.onDismissError) { AppIcon(AppGlyph.CLOSE, "关闭提示") }
        }
    }
}

/** Hosted by LibraryContent after every other page/dialog, so a connection request never loses its confirmation on navigation. */
@Composable
internal fun CameraRegistrationDialogs(state: LibraryUiState, actions: LibraryActions, registering: Boolean, onClose: () -> Unit) {
    val camera = state.camera
    camera.prompt?.let {
        ConnectionConfirmationDialog(it, actions)
        return
    }
    val dismissed = rememberSaveable(state.settings.selectedCameraId, camera.selectionOffered) { mutableStateOf(false) }
    val available = !camera.connected || (camera.activeCameraId == state.settings.selectedCameraId && !state.settings.sonyTransferNotifications)
    if (state.settings.sonySelected && camera.selectionOffered && available && !camera.connecting &&
        !camera.manuallyDisconnected && !camera.sonySelectionOnce && camera.sonyBatch == null) {
        if (!dismissed.value) {
            val later = { dismissed.value = true }
            AlertDialog(onDismissRequest = later, title = { Text("接收机身选择的照片") },
                text = { Text(if (camera.connected) "当前批次完成后接收机身选片？" else "相机有待传照片。通过 Wi-Fi 连接并接收本批照片？") },
                confirmButton = { TextButton(onClick = { later(); actions.onSonyReceive() }) { Text(if (camera.connected) "接收" else "连接并接收") } },
                dismissButton = { TextButton(onClick = later) { Text("稍后") } })
        }
    }
    if (camera.connected && !camera.connecting && !camera.paused && !camera.selectionOffered && camera.sonyBatch == null &&
        camera.make == CameraMake.SONY && !registering) {
        val waiting = camera.tasks.filter { it.confirmResume && it.sourceId == camera.sourceId }
        waiting.firstOrNull()?.batchId?.let { batch ->
            val later = rememberSaveable(camera.generation, batch) { mutableStateOf(false) }
            if (!later.value) {
                val count = waiting.count { it.batchId == batch }
                AlertDialog(onDismissRequest = { later.value = true }, title = { Text("继续上次的导入？") },
                    text = { Text("本批还有 $count 张照片。将重新核对存储卡和原文件，再从已保存的位置继续。") },
                    confirmButton = { TextButton(onClick = {
                        later.value = true
                        actions.onResumeSonyBatch(camera.generation, batch)
                    }) { Text("继续导入") } },
                    dismissButton = { TextButton(onClick = { later.value = true }) { Text("稍后") } })
            }
        }
    }
    if (registering) AlertDialog(onDismissRequest = onClose, title = { Text("登记当前手机") },
        text = { Text("首次 STA 连接可能需要登记手机。开始后请核对机身配对码。") },
        confirmButton = { TextButton(onClick = { onClose(); actions.onBeginRegistration() }) { Text("开始登记") } },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } })
}

@Composable
private fun ConnectionConfirmationDialog(prompt: CameraConfirmation, actions: LibraryActions) {
    val skip = rememberSaveable(prompt.id) { mutableStateOf(false) }
    val target = prompt.target
    val station = prompt.kind == CameraPrompt.NIKON_STATION
    val hotspot = prompt.kind == CameraPrompt.SONY_HOTSPOT
    val (title, text, action) = when (prompt.kind) {
        CameraPrompt.NIKON_RESET_BOND -> Triple("重建系统蓝牙配对？",
            "将解除手机与 $target 的旧蓝牙配对，再请求新的配对码。重配失败时可能需要手动配对。照片和导入记录会保留。", "解除并重配")
        CameraPrompt.NIKON_BLUETOOTH_SETTINGS -> Triple("在系统中取消旧配对",
            "手机未能自动解除旧配对。请在蓝牙设置中只取消 $target 的配对，回到应用后继续核对新配对码。", "打开蓝牙设置")
        CameraPrompt.NIKON_STATION -> Triple("核对机身配对码", "与相机显示一致，并在机身确认后继续。", "已核对，完成登记")
        CameraPrompt.SONY_WIFI_PAIRING -> Triple("登记这台手机",
            "$target 要求单独进行 Wi-Fi 配对。请确认机身名称，继续后在相机上允许这台手机连接。", "开始 Wi-Fi 配对")
        CameraPrompt.SONY_WIFI_REPAIR -> Triple("重新登记这台手机",
            "$target 未接受原有的 Wi-Fi 登记。请核对机身并打开「智能手机连接」，再继续登记。蓝牙配对会保留。", "重新登记")
        CameraPrompt.SONY_HOTSPOT -> Triple("改用相机热点", "$target。改用机身热点时，手机可能暂时无法上网。", "切换")
    }
    val cancel = { actions.onAnswerCameraPrompt(prompt.id, false, false) }
    AlertDialog(onDismissRequest = { if (!station) cancel() }, title = { Text(title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (station) Text(target, style = MaterialTheme.typography.headlineLarge)
            Text(text)
            if (hotspot) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = skip.value, onCheckedChange = { skip.value = it })
                Text("下次直接切换")
            }
        }
    }, confirmButton = {
        TextButton(onClick = {
            if (prompt.kind == CameraPrompt.NIKON_BLUETOOTH_SETTINGS) actions.onOpenBluetoothSettings()
            actions.onAnswerCameraPrompt(prompt.id, true, hotspot && skip.value)
        }) { Text(action) }
    }, dismissButton = { TextButton(onClick = cancel) { Text(if (station) "取消并断开" else "取消") } })
}
