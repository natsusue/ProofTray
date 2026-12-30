package org.prooftray.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.prooftray.app.camera.CameraConnection
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraMode
import org.prooftray.app.camera.ConnectionPhase
import org.prooftray.app.camera.keepWifiInBackground
import org.prooftray.app.camera.sony.SonyAccess

internal enum class CameraPanel { DEVICES, SEARCH, MANUAL, DIAGNOSTICS }

@Composable
internal fun CameraScreen(
    state: LibraryUiState, actions: LibraryActions, onBrowse: () -> Unit, onRegister: () -> Unit,
    modifier: Modifier = Modifier, initialPanel: CameraPanel? = null
) {
    var panel by rememberSaveable { mutableStateOf(initialPanel) }
    var manualMode by rememberSaveable(state.settings.selectedCameraId) { mutableStateOf(CameraMode.AP) }
    var menu by remember { mutableStateOf(false) }
    fun openPanel(next: CameraPanel?) {
        menu = false
        if (panel == CameraPanel.SEARCH && next != panel) actions.onStopBleScan()
        panel = next
        if (next == CameraPanel.SEARCH && !state.ble.scanning) actions.onScanBle()
    }
    BackHandler(enabled = panel != null) { openPanel(null) }
    val summary = cameraConnectionSummary(state)
    val addReason = state.addCameraBlockReason(summary)
    val switcher = rememberCameraSwitcher(state, actions) { openPanel(null) }
    val saved = state.settings.selectedAddress.isNotBlank()
    val nikon = state.hasSelectedNikon
    val pairing = state.camera.pairingTarget
    val showNikonDiagnostics = if (pairing != null) pairing.make == CameraMake.NIKON else !state.settings.sonySelected
    LaunchedEffect(initialPanel) {
        if (initialPanel == CameraPanel.SEARCH && panel == CameraPanel.SEARCH && !state.ble.scanning && addReason == null) actions.onScanBle()
    }
    val primary = cameraPrimaryAction(state, summary)
    LazyColumn(modifier = modifier, contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CameraHero(state, summary, onSelect = { openPanel(CameraPanel.DEVICES) }) {
                    Box {
                        IconButton(onClick = { menu = true }) { AppIcon(AppGlyph.MORE, "连接选项") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            ConnectionMenuItem("添加新相机", addReason) { openPanel(CameraPanel.SEARCH) }
                            if (!state.camera.connected) {
                                ConnectionMenuItem("通过局域网连接", "等待当前连接操作完成".takeIf { summary.busy }) {
                                    manualMode = CameraMode.STA
                                    openPanel(CameraPanel.MANUAL)
                                    actions.onDiscoverCamera()
                                }
                            }
                            ConnectionMenuItem("手动连接相机热点", "等待当前连接操作完成".takeIf { summary.busy }) {
                                manualMode = CameraMode.AP
                                openPanel(CameraPanel.MANUAL)
                            }
                            DropdownMenuItem(text = { Text("连接诊断") }, onClick = { openPanel(CameraPanel.DIAGNOSTICS) })
                        }
                    }
                }
                val failed = state.camera.connectionPhase == ConnectionPhase.FAILED && !summary.busy && !state.camera.connected
                if (summary.busy || state.automatic.transferring || (saved && !summary.bluetoothReady && !state.camera.connected)) {
                    if (summary.detail.isNotBlank() && summary.detail != state.camera.message) {
                        Text(summary.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (state.camera.connectionTrail.isNotEmpty() &&
                    state.camera.connectionPhase !in setOf(ConnectionPhase.IDLE, ConnectionPhase.DISCONNECTING)) {
                    ConnectionSteps(state.camera)
                }
                if (failed) {
                    ErrorNotice(state.camera.message ?: summary.detail.ifBlank { "Wi-Fi 连接未完成" }) {
                        if (nikon && !state.camera.bluetoothAssisted) TextButton(onClick = actions.onRetryConnection) { Text("重试上次连接") }
                        TextButton(onClick = { openPanel(CameraPanel.DIAGNOSTICS) }) { Text("诊断") }
                    }
                    ConnectionTroubleshooting(state.camera.connectionMake)
                } else state.camera.message?.let { ErrorNotice(it) }
                if (state.camera.connected && !state.settings.keepWifiInBackground(state.camera.make, state.camera.wifiMode)) {
                    Text("切到后台会断开 Wi-Fi 并保留断点。需要后台传图时，可在“设置 → 功耗与响应”中开启。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state.camera.sonyBatch?.let { version ->
                    val generation = state.camera.generation
                    var confirm by rememberSaveable(generation, version) { mutableStateOf(false) }
                    TextButton(onClick = { confirm = true }) { Text("停止本批机身选片") }
                    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text("停止本批机身选片？") },
                        text = { Text("将向支持的机身请求取消本批发送，保留已保存的照片和未完成的断点。") },
                        confirmButton = { TextButton(onClick = { confirm = false; actions.onCancelSonyBatch(generation, version) }) { Text("停止") } },
                        dismissButton = { TextButton(onClick = { confirm = false }) { Text("继续接收") } })
                }
                if (summary.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (primary.action != CameraAction.NONE && panel != CameraPanel.MANUAL && panel != CameraPanel.SEARCH) {
                    PrimaryAction(primary.label, {
                        performCameraAction(primary.action, actions, onBrowse, ::openPanel)
                    }, modifier = Modifier.fillMaxWidth(), glyph = primary.glyph)
                }
                key(state.settings.selectedCameraId) {
                    ManualConnection(state, actions, visible = panel == CameraPanel.MANUAL, mode = manualMode,
                        onModeChange = { manualMode = it }, onRegister = onRegister, onConnect = { config ->
                            openPanel(null)
                            actions.onConnectCamera(config)
                        })
                }
                if (nikon) {
                    val wifi = state.camera.connected
                    val bluetooth = summary.bluetoothReady
                    val reconnectBle = failed && bluetooth
                    val canSwitchBluetooth = wifi || (!state.automatic.transferring && (!bluetooth || reconnectBle))
                    val label = when {
                        wifi -> "切换到蓝牙"
                        !state.ble.adapterEnabled -> "打开手机蓝牙"
                        state.ble.pairingInProgress -> "正在连接蓝牙"
                        state.automatic.transferring -> "蓝牙传图中"
                        reconnectBle -> "重新连接蓝牙"
                        bluetooth -> "蓝牙已连接"
                        else -> "连接蓝牙"
                    }
                    val statusOnly = !wifi && state.ble.adapterEnabled &&
                        (state.ble.pairingInProgress || state.automatic.transferring || (bluetooth && !reconnectBle))
                    if (statusOnly) Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppIcon(AppGlyph.BLUETOOTH)
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    } else {
                        val enabled = !state.camera.connecting && !state.ble.pairingInProgress &&
                            (!state.ble.adapterEnabled || canSwitchBluetooth)
                        OutlinedButton(onClick = if (state.ble.adapterEnabled) actions.onSwitchToBluetooth else actions.onOpenBluetoothSettings,
                            enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(label) }
                        if (!enabled) Text("等待当前连接操作完成", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (state.camera.connected && state.camera.nikonWmu && !summary.busy) {
                    TextButton(onClick = { actions.onCheckWmuTransfers(state.camera.generation) }, enabled = !state.camera.paused) {
                        Text("接收机身标记的 JPEG 副本")
                    }
                }
                val canDisconnect = state.camera.connected || state.camera.sonyControlConnected ||
                    state.ble.authenticated || state.automatic.transferring
                if (!summary.busy && canDisconnect) {
                    TextButton(onClick = actions.onDisconnectCamera) { Text("断开相机") }
                }
                if (nikon && !summary.busy && state.ble.adapterEnabled && !state.camera.connected) {
                    if (state.automatic.transferring) TextButton(onClick = actions.onDisconnectControl) { Text("停止蓝牙接收") }
                    else if (summary.bluetoothReady) TextButton(onClick = actions.onCheckBluetoothTransfers) { Text("接收待传照片") }
                }
            }
        }
        item {
            AnimatedVisibility(panel == CameraPanel.SEARCH) {
                SectionCard("添加新相机", "在机身的智能手机连接菜单中开始配对。", AppGlyph.BLUETOOTH) {
                    if (state.ble.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(state.ble.message, style = MaterialTheme.typography.bodySmall)
                    if (!state.ble.scanning && state.ble.cameras.isEmpty()) Text("未发现相机")
                    state.ble.cameras.forEach { camera ->
                        val target = state.settings.cameras.singleOrNull { it.make == camera.make && camera.address.equals(it.controlAddress, true) }
                        val registered = target?.hasScanRegistration == true
                        val status = when {
                            addReason != null -> addReason
                            registered -> "已保存"
                            !camera.pairingAvailable -> "请在机身打开「智能手机连接」"
                            target != null -> "待完成配对"
                            else -> "可配对"
                        }
                        DiscoveredCameraRow(camera.make, target?.selectionLabel(state.settings.cameras) ?: camera.name, status,
                            enabled = (registered || camera.pairingAvailable) && addReason == null) {
                            if (target != null && registered) switcher.selectCamera(target.id)
                            else switcher.switchTo(camera.name) { panel = null; actions.onConnectBle(camera) }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = actions.onScanBle, enabled = !state.ble.scanning && addReason == null) {
                            Text("重新搜索")
                        }
                        TextButton(onClick = { openPanel(null) }) { Text("停止搜索") }
                    }
                    Text("手机和机身出现配对码时，请核对后确认。", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            AnimatedVisibility(panel == CameraPanel.DIAGNOSTICS) {
                SectionCard("连接诊断", glyph = AppGlyph.SETTINGS) {
                    LaunchedEffect(state.camera.generation, state.camera.connected) { actions.onRefreshDiagnostics() }
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (pairing == null) Text(state.camera.stage)
                            else if (!showNikonDiagnostics) Text("蓝牙配对 · ${state.camera.stage}")
                            state.camera.protocolDiagnostic?.let { Text(it) }
                            state.camera.sessionDetails?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            state.camera.lastDisconnect?.let { Text("上次中断\n$it", style = MaterialTheme.typography.bodySmall) }
                            TextButton(onClick = actions.onRefreshDiagnostics) { Text("更新诊断") }
                            if (pairing == null) {
                                state.camera.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                                TextButton(onClick = actions.onOpenWifi) { Text("系统 Wi-Fi 面板") }
                            }
                            if (showNikonDiagnostics) {
                                Text("蓝牙：${state.ble.message}")
                                state.ble.history.forEachIndexed { index, message ->
                                    Text("${index + 1}. $message", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (showNikonDiagnostics && pairing == null) {
                            TextButton(onClick = actions.onDiscoverClassic, enabled = saved && !summary.busy && !state.camera.connected) {
                                Text("重新检查配对")
                            }
                        }
                        TextButton(onClick = actions.onOpenBluetoothSettings) { Text("系统蓝牙设置") }
                    }
                    if (state.camera.connected && state.camera.make == CameraMake.NIKON) {
                        TextButton(onClick = actions.onDisconnectWifi) { Text("仅断开 Wi-Fi") }
                    }
                }
            }
        }
        if (panel == CameraPanel.MANUAL || panel == CameraPanel.DIAGNOSTICS) item {
            TextButton(onClick = { openPanel(null) }) { Text("收起") }
        }
    }
    if (panel == CameraPanel.DEVICES) {
        CameraDeviceSheet(state, actions, addReason, switcher, { openPanel(CameraPanel.SEARCH) }, { openPanel(null) })
    }
}

@Composable
private fun CameraHero(state: LibraryUiState, summary: CameraConnectionSummary, onSelect: () -> Unit, menu: @Composable () -> Unit) {
    val camera = state.camera
    val make = camera.pairingTarget?.make ?: when {
        camera.connected -> camera.make
        else -> state.settings.selectedCamera?.make ?: CameraMake.OTHER
    }
    val canSelect = state.settings.cameras.isNotEmpty()
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(enabled = canSelect, role = Role.Button, onClickLabel = "查看我的相机", onClick = onSelect),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CameraBadge(make)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(state.connectionCameraName.ifBlank { "我的相机" }, Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (canSelect) AppIcon(AppGlyph.CHEVRON_DOWN)
                    }
                    StatusPill(summary.title, summary.statusTone(camera), dot = true, maxLines = 2)
                }
            }
            menu()
        }
    }
}

@Composable
private fun CameraBadge(make: CameraMake) {
    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.secondaryContainer) {
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            when (make) {
                CameraMake.NIKON -> Text("Nikon", style = MaterialTheme.typography.labelSmall)
                CameraMake.SONY -> Text("SONY", style = MaterialTheme.typography.labelSmall)
                CameraMake.OTHER -> AppIcon(AppGlyph.CAMERA, "相机")
            }
        }
    }
}

@Composable
private fun DiscoveredCameraRow(make: CameraMake, name: String, status: String, enabled: Boolean, onClick: () -> Unit) {
    ListItem(headlineContent = { Text(name.ifBlank { "相机" }) }, supportingContent = { Text(status) },
        leadingContent = { CameraBadge(make) }, colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.55f).clickable(enabled = enabled, role = Role.Button, onClick = onClick))
}

@Composable
private fun ConnectionMenuItem(title: String, disabledReason: String?, onClick: () -> Unit) {
    DropdownMenuItem(enabled = disabledReason == null, onClick = onClick, text = {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title)
            if (disabledReason != null) Text(disabledReason, style = MaterialTheme.typography.bodySmall)
        }
    })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManualConnection(state: LibraryUiState, actions: LibraryActions, visible: Boolean, mode: CameraMode,
    onModeChange: (CameraMode) -> Unit, onRegister: () -> Unit, onConnect: (CameraConnection) -> Unit) {
    var apHost by rememberSaveable { mutableStateOf("") }
    var staHost by rememberSaveable { mutableStateOf("") }
    var ssid by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("15740") }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var manualAuth by remember { mutableStateOf(false) }
    var user by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var fingerprint by remember { mutableStateOf("") }
    val access = remember(manualAuth, user, secret, fingerprint) {
        if (manualAuth) runCatching { SonyAccess(user.trim(), secret, fingerprint) }.getOrNull() else null
    }
    val host = if (mode == CameraMode.AP) apHost else staHost
    val portNumber = port.toIntOrNull()
    val enabled = !state.camera.connecting && !state.ble.pairingInProgress
    AnimatedVisibility(visible) {
        SectionCard("手动连接", glyph = AppGlyph.WIFI) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(CameraMode.AP to "相机热点", CameraMode.STA to "同一局域网").forEachIndexed { index, (option, label) ->
                    SegmentedButton(selected = mode == option, onClick = { onModeChange(option) }, enabled = enabled,
                        shape = SegmentedButtonDefaults.itemShape(index, 2)) { Text(label) }
                }
            }
            if (mode == CameraMode.AP) {
                Text("先开启相机热点", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(ssid, { ssid = it }, label = { Text("热点名称（留空使用当前 Wi-Fi）") }, singleLine = true,
                    enabled = enabled, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(password, { password = it }, label = { Text("热点密码") }, singleLine = true, enabled = enabled,
                    modifier = Modifier.fillMaxWidth(), visualTransformation = PasswordVisualTransformation())
                TextButton(onClick = actions.onOpenWifi) { Text("系统 Wi-Fi 设置") }
            } else {
                Text("手机与相机连接同一网络，相机保持等待连接。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(staHost, { staHost = it }, label = { Text("相机 IP") }, singleLine = true, enabled = enabled,
                    modifier = Modifier.fillMaxWidth())
                TextButton(onClick = actions.onDiscoverCamera, enabled = enabled) { Text("搜索局域网相机") }
                state.cameraEndpoints.forEach { endpoint ->
                    val selected = staHost == endpoint.host && port == endpoint.port.toString()
                    val status = "${endpoint.host}:${endpoint.port} · " + when {
                        endpoint.registration -> if (selected) "已选中，连接时核对配对码" else "可登记手机"
                        endpoint.sonyWifiRejected -> if (selected) "已选中，连接时重新登记手机" else "需要重新登记手机"
                        endpoint.sonyWifiPairing -> if (selected) "已选中，首次连接请在机身确认" else "支持 Wi-Fi 配对"
                        selected -> "已选中"
                        else -> "局域网已发现"
                    }
                    DiscoveredCameraRow(endpoint.make, endpoint.name, status, enabled) {
                        staHost = endpoint.host
                        port = endpoint.port.toString()
                        if (endpoint.make != CameraMake.SONY) manualAuth = false
                    }
                }
                if (state.camera.connected && state.camera.make == CameraMake.NIKON) {
                    TextButton(onClick = onRegister) { Text("首次连接：登记手机") }
                }
            }
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起端口与地址" else "端口与地址") }
            AnimatedVisibility(advanced) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (mode == CameraMode.AP) OutlinedTextField(apHost, { apHost = it }, label = { Text("相机 IP（留空使用热点网关）") },
                        singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(port, { port = it }, label = { Text("PTP/IP 端口") }, singleLine = true, enabled = enabled,
                        modifier = Modifier.fillMaxWidth())
                }
            }
            TextButton(onClick = { manualAuth = !manualAuth; if (!manualAuth) secret = "" }, enabled = enabled) {
                Text(if (manualAuth) "收起索尼访问认证" else "手动输入索尼访问认证")
            }
            if (manualAuth) {
                Text("请查看机身「访问认证信息」。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(user, { user = it }, label = { Text("相机用户名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(secret, { secret = it }, label = { Text("访问密码") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(fingerprint, { fingerprint = it }, label = { Text("机身 SHA-256 指纹") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
            }
            PrimaryAction("连接", onClick = {
                val make = when {
                    manualAuth -> CameraMake.SONY
                    mode == CameraMode.STA -> state.cameraEndpoints.singleOrNull { it.host == host.trim() && it.port == portNumber }?.make
                    else -> null
                }
                if (portNumber != null) onConnect(CameraConnection(mode, host, portNumber,
                    if (mode == CameraMode.AP) ssid else "", if (mode == CameraMode.AP) password else "",
                    sonyAccess = access, make = make ?: CameraMake.OTHER))
                if (manualAuth) secret = ""
            }, modifier = Modifier.fillMaxWidth(), enabled = enabled && portNumber != null && portNumber in 1..65535 &&
                (!manualAuth || access != null) && (mode == CameraMode.AP || host.isNotBlank()), glyph = AppGlyph.WIFI)
        }
    }
}
