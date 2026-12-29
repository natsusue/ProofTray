package org.prooftray.app.camera.nikon

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.prooftray.app.camera.AutoDownloadState
import org.prooftray.app.camera.BleState
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraState
import org.prooftray.app.camera.DownloadChannel
import org.prooftray.app.camera.DownloadStatus
import org.prooftray.app.camera.NikonIdleAlarm
import org.prooftray.app.camera.cameraBluetoothName
import org.prooftray.app.camera.cameraSerial
import org.prooftray.app.camera.cameraSerialMatches
import org.prooftray.app.camera.dataReady
import org.prooftray.app.camera.task.TransferOwner
import org.prooftray.app.camera.wifiHasPriority
import org.prooftray.app.data.AppSettingsRepository
import org.prooftray.app.data.PhotoRepository
import org.prooftray.app.domain.AutoDownloadKind
import org.prooftray.app.domain.BluetoothRole
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.SavedCamera

/** Bluetooth checks pending images once on connection, then waits for camera notifications instead of polling. */
internal class NikonBluetoothAutomation(
    private val context: Context, scope: CoroutineScope, private val settings: AppSettingsRepository,
    private val host: NikonTransferHost, private val reports: NikonReports
) {
    private data class Policy(
        val enabled: Boolean, val kind: AutoDownloadKind,
        val control: String, val transfer: String, val role: BluetoothRole
    )
    private val mutableState = reports.automatic
    val state = mutableState.asStateFlow()
    private class ActiveTransfer(val connection: BluetoothLssLink, val manual: Boolean) {
        val migrated = CompletableDeferred<Unit>()
        var offer: NikonWifiHandoff? = null
    }
    private val bluetooth = AtomicReference<ActiveTransfer?>(null)
    private val bluetoothTransfers = Mutex()
    private val retryVersion = AtomicInteger()
    private val transferIntent = AtomicInteger()
    private val transferRetry = BluetoothRetryBudget()
    private val manualRetryFinished = Channel<Unit>(Channel.CONFLATED)
    private val standbyAllowed = reports.standbyAllowed
    val standbyEnabled = standbyAllowed.asStateFlow()
    private val standbyRestart = MutableStateFlow(0)
    private var backgroundState = AutoDownloadState()
    private val repository = PhotoRepository.get(context)
    private data class WifiStatus(
        val connected: Boolean, val connecting: Boolean, val generation: Int, val manuallyDisconnected: Boolean
    )
    private data class BleControl(
        val ready: Boolean, val address: String, val wifiRequested: Boolean, val allowReconnect: Boolean = true,
        val adapterEnabled: Boolean = true, val scanning: Boolean = false, val restart: Int = 0, val pairing: Boolean = false
    )
    private val bluetoothHandoff = MutableStateFlow<BleControl?>(null)

    init {
        scope.launch {
            val policy = settings.state.map {
                Policy(it.selectedCamera?.make == CameraMake.NIKON && it.autoDownload && it.autoKind == AutoDownloadKind.CAMERA_JPEG, it.autoKind,
                    it.controlAddress, it.transferAddress, it.bluetoothRole)
            }.distinctUntilChanged()
            val connection = host.camera.map {
                WifiStatus(it.connected, it.connecting, it.generation, it.manuallyDisconnected)
            }.distinctUntilChanged()
            val control = combine(host.ble.state, bluetoothHandoff, standbyAllowed, standbyRestart) { current, handoff, allowed, restart ->
                handoff?.copy(wifiRequested = current.wifiRequested, allowReconnect = allowed, adapterEnabled = current.adapterEnabled)
                    ?: BleControl(current.dataReady, current.connectedAddress, current.wifiRequested, allowed,
                        current.adapterEnabled, current.scanning, if (current.dataReady) 0 else restart, current.pairingInProgress)
            }
                .distinctUntilChanged()
            combine(policy, connection, control) { value, wifi, ble -> Triple(value, wifi, ble) }
                .distinctUntilChanged()
                .onEach { cancelAutomaticBluetooth() }
                .collectLatest { (value, wifi, control) ->
                    try {
                        when {
                            !value.enabled -> report(false, "未开启尼康蓝牙自动接收")
                            wifi.manuallyDisconnected || !control.allowReconnect -> report(false, "蓝牙已断开，重新连接后恢复自动接收")
                            !control.adapterEnabled -> report(false, "手机蓝牙已关闭，开启后恢复待传监听")
                            wifiHasPriority(control.wifiRequested, wifi.connecting, wifi.connected) -> report(false, "Wi-Fi 优先，蓝牙自动接收暂候")
                            control.scanning -> report(false, "正在搜索相机，自动接收暂候")
                            value.control.isBlank() || value.transfer.isBlank() -> report(false, "请先关联相机控制和传图设备")
                            control.pairing -> report(false, "正在恢复相机控制连接")
                            !control.ready || control.address != value.control -> watchBluetoothStandby()
                            else -> watchBluetooth(value)
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { report(false, error.message ?: "蓝牙自动接收中断") }
                    finally { cancelAutomaticBluetooth() }
                }
        }
    }

    @Synchronized
    fun clearDeviceState() {
        transferRetry.reset()
        backgroundState = AutoDownloadState()
        mutableState.value = backgroundState
    }

    fun allowStandbyReconnect(allowed: Boolean) {
        if (allowed) transferRetry.reset()
        standbyAllowed.value = allowed
    }

    fun recheckStandby() {
        if (standbyAllowed.value && !state.value.watching && !state.value.checking && !state.value.transferring &&
            !host.ble.state.value.dataReady && !host.ble.state.value.pairingInProgress) standbyRestart.value++
    }

    fun standbyFailed(error: Exception) {
        transferRetry.failed(SystemClock.elapsedRealtime(), error)
    }

    fun canReconnectAutomatically(): Boolean = settings.state.value.selectedCamera?.make == CameraMake.NIKON && standbyAllowed.value &&
        host.ble.state.value.adapterEnabled &&
        !host.ble.state.value.pairingInProgress && !state.value.checking && !transferRetry.state().exhausted &&
        !host.ble.state.value.scanning && !host.ble.state.value.wifiRequested && !host.camera.value.connected &&
        !host.camera.value.connecting && !host.camera.value.manuallyDisconnected &&
        settings.state.value.autoDownload && settings.state.value.autoKind == AutoDownloadKind.CAMERA_JPEG

    private suspend fun watchBluetoothStandby() {
        val saved = settings.state.value
        val target = saved.selectedCamera ?: return
        val name = target.name
        val others = saved.cameras.filter { it.make == CameraMake.NIKON && it.id != target.id }
        val sameName = others.any { matchesCameraName(it.name, setOf(name)) }
        if (cameraBluetoothName(name).isBlank()) { report(false, "请先连接所选相机以记录名称"); return }
        if (host.ble.scanner.pairedDevices().none { it.address == settings.state.value.transferAddress }) {
            report(false, "系统配对已移除，请先手动配对相机")
            return
        }
        while (currentCoroutineContext().isActive) {
            val retry = transferRetry.state()
            if (retry.exhausted) { report(false, retry.blockedReason ?: "蓝牙传输连续失败，请检查连接后手动重试"); return }
            delay(transferRetry.state().delayMillis(SystemClock.elapsedRealtime()))
            report(true, "BLE 已断开，正在等待所选相机的待传广播")
            val camera = host.ble.scanner.awaitNikonTransfer(setOf(name), { issue ->
                report(true, issue ?: "正在等待所选相机的待传广播")
            }) { candidate ->
                candidate.address.equals(target.controlAddress, true) || ((!sameName || target.serial.isNotBlank()) &&
                    others.none { it.controlAddress.equals(candidate.address, true) })
            }
            if (host.ble.state.value.pairingInProgress || state.value.checking) return
            report(true, "机身有待传照片，正在恢复蓝牙连接")
            host.reconnectBluetooth(camera, target.id)
            currentCoroutineContext().ensureActive()
        }
    }

    @Synchronized
    fun beginManualCheck(): Boolean {
        if (state.value.checking) return false
        retryVersion.incrementAndGet()
        allowStandbyReconnect(true)
        mutableState.value = state.value.copy(checking = true, message = "正在检查蓝牙连接", lastCheckResult = "")
        return true
    }

    @Synchronized
    fun manualProgress(message: String) {
        if (state.value.checking) mutableState.value = state.value.copy(message = message)
    }

    @Synchronized
    fun finishManualCheck(result: String) {
        mutableState.value = backgroundState.copy(lastCheckMillis = System.currentTimeMillis(), lastCheckResult = result)
        if (transferRetry.state().failures > 0 || host.ble.state.value.imageTransferRequested) manualRetryFinished.trySend(Unit)
    }

    suspend fun checkBluetoothOnce(retryIds: Set<String>?): String {
        val saved = settings.state.value
        val policy = Policy(true, AutoDownloadKind.CAMERA_JPEG, saved.controlAddress, saved.transferAddress, saved.bluetoothRole)
        return checkNotNull(transferBluetoothBatch(policy, manual = true, retryIds = retryIds, progress = ::manualProgress))
    }

    /** The import coroutine offers its RFCOMM socket only between completed batches. */
    fun takeWifiHandoff(camera: SavedCamera): NikonWifiHandoff? {
        val active = bluetooth.get() ?: return null
        return synchronized(active) {
            val offer = active.offer ?: return null
            if (!offer.matches(camera) || !active.connection.canMigrate || !bluetooth.compareAndSet(active, null)) return null
            active.migrated.complete(Unit)
            offer
        }
    }

    fun cancelActiveBluetooth() {
        transferIntent.incrementAndGet()
        bluetooth.getAndSet(null)?.connection?.close()
        bluetoothHandoff.value = null
    }

    private fun cancelAutomaticBluetooth() {
        val active = bluetooth.get() ?: return
        if (!active.manual && bluetooth.compareAndSet(active, null)) {
            active.connection.close()
            bluetoothHandoff.value = null
        }
    }

    suspend fun awaitBluetoothIdle() { bluetoothTransfers.withLock { } }

    private suspend fun watchBluetooth(policy: Policy) = coroutineScope {
        val triggers = Channel<Unit>(Channel.CONFLATED)
        val notifications = launch { host.ble.transferRequests.collect { triggers.trySend(Unit) } }
        val manualFinished = launch { for (signal in manualRetryFinished) triggers.trySend(Unit) }
        // A request may predate the notification subscription, especially after manual pairing or reconnecting.
        triggers.trySend(Unit)
        var retryJob: Job? = null
        report(true, "蓝牙已就绪，正在检查相机待传照片")
        Log.i("ProofTray.Bluetooth", "automatic check scheduled: control connection ready")
        try {
            for (signal in triggers) {
                if (state.value.checking) continue
                val retry = transferRetry.state()
                if (retry.exhausted) { report(false, retry.blockedReason ?: "蓝牙传图连续失败，已停止自动尝试；请手动重试"); continue }
                retryJob?.cancel()
                retryJob = null
                val remaining = retry.delayMillis(SystemClock.elapsedRealtime())
                if (remaining > 0) {
                    report(true, "蓝牙传图未完成，稍后重试（${retry.failures}/${BluetoothRetryBudget.LIMIT}）")
                    retryJob = launch { delay(remaining); triggers.trySend(Unit) }
                    continue
                }
                if (host.camera.value.paused) {
                    report(true, "蓝牙自动导入已暂停")
                    host.camera.first { !it.paused }
                }
                val failuresBeforeAttempt = transferRetry.state().failures
                try {
                    val result = transferBluetoothBatch(policy, manual = false, notifications = triggers) { report(true, it) }
                    if (result != null) report(!transferRetry.state().exhausted, result)
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    report(true, "本批蓝牙接收已取消，等待下一次机身通知")
                }
                catch (_: NikonTransferPaused) { report(true, "蓝牙已暂停，关闭数据连接并保留待传照片"); triggers.trySend(Unit) }
                catch (error: Exception) {
                    if (!host.ble.state.value.adapterEnabled || host.ble.state.value.wifiRequested || !settings.state.value.autoDownload ||
                        settings.state.value.autoKind != policy.kind) {
                        throw CancellationException("自动传输策略已改变").also { it.initCause(error) }
                    }
                    val previous = transferRetry.state()
                    val failure = if (previous.failures == failuresBeforeAttempt) {
                        transferRetry.failed(SystemClock.elapsedRealtime(), error)
                    } else previous
                    Log.w("ProofTray.Bluetooth", "automatic transfer attempt=${failure.failures} failed", error)
                    val reason = error.message ?: "蓝牙连接中断"
                    val detail = when {
                        failure.blockedReason != null -> failure.blockedReason
                        failure.exhausted -> "蓝牙重试已达上限，请手动重试。$reason"
                        else -> "蓝牙传图未完成（${failure.failures}/${BluetoothRetryBudget.LIMIT}）· $reason"
                    }
                    report(!failure.exhausted, detail)
                    if (!failure.exhausted) retryJob = launch {
                        delay(failure.delayMillis(SystemClock.elapsedRealtime())); triggers.trySend(Unit)
                    }
                }
            }
        } finally { notifications.cancel(); manualFinished.cancel(); retryJob?.cancel(); triggers.close() }
    }

    private enum class IdleResult { LEAVE, TRANSFER, ELAPSED }

    /** Receive a new batch immediately. On expiry check the current owner and work, including a location fix in flight. */
    private suspend fun waitForClassicTransfer(
        active: ActiveTransfer, notifications: ReceiveChannel<Unit>
    ): Boolean = coroutineScope {
        val connection = active.connection
        fun leave(camera: CameraState, auto: AutoDownloadState, control: BleState) =
            camera.paused || camera.manuallyDisconnected || auto.checking || !control.adapterEnabled ||
                wifiHasPriority(control.wifiRequested, camera.connecting, camera.connected)
        val stopping = async { combine(host.camera, state, host.ble.state, ::leave).first { it } }
        try {
            var next = IdleResult.ELAPSED
            while (next == IdleResult.ELAPSED) {
                next = NikonIdleAlarm.Ticket(context).use { alarm ->
                    alarm.arm()
                    withTimeoutOrNull(NikonIdleAlarm.IDLE_MILLIS) {
                        select {
                            stopping.onAwait { IdleResult.LEAVE }
                            active.migrated.onAwait { IdleResult.LEAVE }
                            connection.transferSignals.onReceiveCatching {
                                if (it.getOrNull() == true) IdleResult.TRANSFER else IdleResult.LEAVE
                            }
                            notifications.onReceiveCatching { if (it.isSuccess) IdleResult.TRANSFER else IdleResult.LEAVE }
                            alarm.elapsed.onAwait { IdleResult.ELAPSED }
                        }
                    } ?: IdleResult.ELAPSED
                }
                val camera = host.camera.value
                val control = host.ble.state.value
                if (!connection.live || bluetooth.get()?.connection !== connection || leave(camera, state.value, control)) break
                if (next == IdleResult.ELAPSED) {
                    val event = connection.transferSignals.tryReceive().getOrNull()
                    if (event == false || connection.transferStopped) break
                    if (event == true || notifications.tryReceive().isSuccess || control.imageTransferRequested) next = IdleResult.TRANSFER
                    else if (reports.locationSample.get() == null && !state.value.transferring &&
                        host.imports.store.tasks.value.none { it.channel == DownloadChannel.BLUETOOTH && it.status == DownloadStatus.RUNNING }) break
                }
            }
            next == IdleResult.TRANSFER && connection.live && bluetooth.get()?.connection === connection &&
                !leave(host.camera.value, state.value, host.ble.state.value)
        } finally { stopping.cancel() }
    }

    private suspend fun transferBluetoothBatch(
        policy: Policy, manual: Boolean, retryIds: Set<String>? = null, notifications: ReceiveChannel<Unit>? = null, progress: (String) -> Unit
    ): String? = bluetoothTransfers.withLock {
        currentCoroutineContext().ensureActive()
        if (!manual && state.value.checking) return@withLock null
        val intent = transferIntent.get()
        val cameraId = settings.state.value.selectedCameraId
        val generation = host.camera.value.generation
        host.imports.awaitReady()
        currentCoroutineContext().ensureActive()
        check(!wifiHasPriority(host.ble.state.value.wifiRequested, host.camera.value.connecting, host.camera.value.connected)) {
            "Wi-Fi 正在连接或传输，请断开 Wi-Fi 会话后重试蓝牙"
        }
        check(policy.transfer.isNotBlank()) { "请先关联已配对的蓝牙传图设备" }
        if (host.camera.value.paused) throw NikonTransferPaused()
        val radio = host.ble.classicControl(policy.control, policy.transfer, policy.role)
        val control = radio.snapshot
        val power = context.getSystemService(PowerManager::class.java)
        val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProofTray:bluetooth-transfer")
        val canHold = !manual && policy.enabled && radio.cooperative
        val connection = BluetoothLssLink(context, policy.transfer, radio.role)
        val active = ActiveTransfer(connection, manual)
        bluetooth.set(active)
        val retryEpoch = retryVersion.get()
        setTransferring(true)
        val releaseControl = radio.releaseControl
        var handedOff = false
        var downloaded = 0
        var lastImportedId: String? = null
        fun current(): Boolean {
            val session = host.camera.value
            return transferIntent.get() == intent && bluetooth.get() === active && settings.state.value.selectedCameraId == cameraId &&
                session.generation == generation && !wifiHasPriority(host.ble.state.value.wifiRequested, session.connecting, session.connected)
        }
        try {
            wake.acquire(10 * 60 * 1000L)
            if (!current()) throw CancellationException("蓝牙传图请求已更换")
            progress("正在建立蓝牙数据通道并读取待传列表")
            connection.prepare()
            currentCoroutineContext().ensureActive()
            if (!current()) throw CancellationException("蓝牙数据通道已更换")
            // The peer may drop GATT immediately after it acknowledges the change of radio.
            if (releaseControl) bluetoothHandoff.value = BleControl(true, control.connectedAddress, false)
            val sppLength = radio.request(::current)
            currentCoroutineContext().ensureActive()
            if (releaseControl) {
                handedOff = true
                Log.i("ProofTray.Bluetooth", "handing BLE control over to classic data connection")
                host.ble.disconnectForHandoff(control.connectedAddress, radio.link)
                host.ble.connectionMessage("BLE 控制已释放，正在通过经典蓝牙传图")
            }
            connection.connect(host.clientIdentity(), sppLength)
            val dataSerial = cameraSerial(connection.device.optString("serial"))
            val controlSerial = cameraSerial(control.serialNumber)
            check(cameraSerialMatches(dataSerial, controlSerial)) { "传图设备与 BLE 控制设备的机身序列号不同，请检查关联" }
            val model = connection.device.optString("model")
            val source = dataSerial?.let { "$model:$it" } ?: "bluetooth:${policy.transfer}"
            val owner = TransferOwner(CameraMake.NIKON, cameraId, source)
            if (retryIds != null && host.imports.store.tasks.value.none { it.id in retryIds && it.owner.accepts(owner) && it.canTransfer }) {
                return@withLock "所选任务已结束或不属于当前机身，未接收其他照片"
            }
            val transfers = NikonBluetoothTransfers(host.imports, owner, generation,
                current = { connection.live && current() }, cancelInput = connection::close)
            val receiver = NikonBluetoothReceiver(host, radio, connection, policy.transfer, source, model,
                repository.importedKeys().toMutableSet(), transfers, retryIds)
            var result: String
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!wake.isHeld) wake.acquire(10 * 60 * 1000L)
                setTransferring(true)
                val preferred = if (settings.state.value.nikonAuto8Mp) DownloadVariant.CAMERA_JPEG_8MP else DownloadVariant.CAMERA_JPEG
                val batch = receiver.receive(preferred, progress) { importedId ->
                    if (manual) lastImportedId = importedId else host.imports.announce(1, importedId, automatic = true)
                    downloaded++
                }
                if (batch.changed && !connection.transferStopped && connection.live) continue
                if (!manual && !connection.transferStopped) batch.busy?.let { throw it }
                if (batch.complete) transferRetry.reset()
                result = when {
                    connection.transferStopped -> "机身已停止发送，已接收 $downloaded 张"
                    !batch.complete -> "已接收 $downloaded 张，机身未处理的标记已保留"
                    batch.empty -> "相机待传列表为空，请在机身启用自动选择发送"
                    downloaded == 0 -> "待传照片已导入，无需重复导入"
                    else -> "已接收 $downloaded 张照片"
                }
                if (!canHold || notifications == null || connection.transferStopped || !connection.live) break
                connection.awaitNextBatch()
                synchronized(active) {
                    if (cameraId != null && batch.complete && connection.canMigrate && bluetooth.get() === active) {
                        active.offer = NikonWifiHandoff(connection, cameraId, policy.control, policy.transfer, dataSerial ?: controlSerial)
                    }
                }
                val again = try {
                    setTransferring(false)
                    if (wake.isHeld) wake.release()
                    report(true, "$result · 等待下一批，空闲两分钟后释放蓝牙数据连接")
                    waitForClassicTransfer(active, notifications)
                } finally { synchronized(active) { active.offer = null } }
                if (active.migrated.isCompleted || !again) break
            }
            report(settings.state.value.autoDownload, result)
            result
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (paused: NikonTransferPaused) { throw paused }
        catch (error: Exception) {
            val current = settings.state.value
            if (transferIntent.get() != intent || !host.ble.state.value.adapterEnabled || host.ble.state.value.wifiRequested ||
                (!manual && (!current.autoDownload || current.autoKind != policy.kind || current.transferAddress != policy.transfer))) {
                throw CancellationException("蓝牙传输已取消或让位给其他连接").also { it.initCause(error) }
            }
            if (retryVersion.get() == retryEpoch) transferRetry.failed(SystemClock.elapsedRealtime(), error)
            throw error
        } finally {
            try {
                if (!active.migrated.isCompleted) {
                    try { if (bluetooth.get() === active && currentCoroutineContext().isActive) connection.finishSession() }
                    finally { connection.close() }
                }
                if (handedOff && currentCoroutineContext().isActive && current()) {
                    progress("蓝牙数据通道已关闭，正在恢复 BLE 待机")
                    delay(600)
                    restoreBluetoothStandby(control, policy)
                    Log.i("ProofTray.Bluetooth", "BLE standby restored after data transfer")
                }
                // Closing RFCOMM ended the handed-off session. Releasing on the restored GATT link would disconnect standby again.
                if (!active.migrated.isCompleted && !handedOff && host.wifiSession() == null) radio.release()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Log.w("ProofTray.Bluetooth", "BLE standby recovery failed", error) }
            finally {
                bluetooth.compareAndSet(active, null)
                if (releaseControl) bluetoothHandoff.value = null
                setTransferring(false)
                if (wake.isHeld) wake.release()
                lastImportedId?.let { host.imports.announce(downloaded, it, automatic = false) }
            }
        }
    }

    private suspend fun restoreBluetoothStandby(previous: BleState, policy: Policy) {
        val saved = settings.state.value
        val target = saved.selectedCamera ?: return
        val names = setOf(previous.cameraName, previous.serverName).filter(String::isNotBlank).toSet()
        val serial = cameraSerial(previous.serialNumber) ?: cameraSerial(saved.controlSerial)
        fun checkOwner() {
            val wifi = host.camera.value
            val latest = settings.state.value
            if (wifi.manuallyDisconnected || latest.selectedCameraId != target.id || latest.selectedCamera?.make != CameraMake.NIKON ||
                latest.controlAddress != policy.control || latest.transferAddress != policy.transfer ||
                wifiHasPriority(host.ble.state.value.wifiRequested, wifi.connecting, wifi.connected)) {
                throw CancellationException("当前操作已结束蓝牙待机恢复")
            }
        }
        val restored = host.ble.connectControl(previous.connectedAddress, names, serial, registered = true, known = target, checkOwner = ::checkOwner)
        currentCoroutineContext().ensureActive()
        checkOwner()
        if (restored.connectedAddress != policy.control) settings.update {
            if (it.selectedCameraId != target.id || it.controlAddress != policy.control || it.transferAddress != policy.transfer) {
                throw CancellationException("所选相机已变化")
            }
            it.withCamera(checkNotNull(it.selectedCamera).copy(controlAddress = restored.connectedAddress))
        }
    }

    @Synchronized
    private fun setTransferring(value: Boolean) {
        backgroundState = backgroundState.copy(transferring = value)
        mutableState.value = state.value.copy(transferring = value)
    }

    @Synchronized
    private fun report(watching: Boolean, message: String) {
        backgroundState = AutoDownloadState(watching, message, System.currentTimeMillis(), transferring = state.value.transferring)
        if (!state.value.checking) mutableState.value = backgroundState.copy(lastCheckResult = state.value.lastCheckResult)
    }
}
