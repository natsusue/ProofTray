package org.prooftray.app.camera.nikon

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import org.json.JSONObject
import org.prooftray.app.camera.CameraWifiSettings
import org.prooftray.app.camera.NativePtp
import org.prooftray.app.camera.PtpResponseException
import org.prooftray.app.camera.RemotePhoto
import org.prooftray.app.camera.UnsupportedCameraImage
import org.prooftray.app.camera.decodeCameraWifiSettings
import org.prooftray.app.domain.BluetoothRole
import org.prooftray.app.domain.DownloadVariant
import org.prooftray.app.domain.MediaFormat

private const val GET_LSS_CONNECTION_CONFIGURATION = 0x9532
private const val MIGRATE_CONNECTION_PATH = 0x9533

/** Classic Bluetooth data connection. BLE remains the separate, low-duty-cycle control channel. */
@SuppressLint("MissingPermission")
internal class BluetoothLssLink(context: Context, private val address: String, private val role: BluetoothRole) : NikonWifiTransport {
    private data class Frame(val magic: Int, val kind: Int, val flag: Int, val payload: ByteArray)
    private class Reply(val operation: Int, val transaction: Long) {
        val result = CompletableFuture<ByteArray>()
        val bytes = ByteArrayOutputStream()
        var imageSize = 0L
        var expected = 0L
        var continuation = false
    }

    private val adapter = context.getSystemService(BluetoothManager::class.java).adapter
    private val timeout = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ProofTray-BT-timeout").apply { isDaemon = true }
    }
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var server: BluetoothServerSocket? = null
    @Volatile private var reply: Reply? = null
    @Volatile private var closed = false
    private lateinit var input: DataInputStream
    private var sppLength = 0
    private val events = NikonCommandScheduler(this) { close() }
    private var transaction = 0L
    lateinit var device: JSONObject
        private set
    private var operations = emptySet<Int>()
    private val profile by lazy {
        NikonImageProfile(device.optString("model"), device.optString("version")) { operation, arguments -> command(operation, arguments) }
    }
    @Volatile private var sessionOpened = false
    @Volatile var transferStopped = false
        private set
    @Volatile private var inBatch = false
    @Volatile private var listRequested = false
    private var automaticOpen = false
    private val wifiKey = AtomicReference<ByteArray?>(null)
    private val triggers = Channel<Boolean>(Channel.CONFLATED)
    val transferSignals: ReceiveChannel<Boolean> get() = triggers
    val live: Boolean get() = !closed && sessionOpened

    fun prepare() {
        require(role != BluetoothRole.AUTOMATIC) { "蓝牙连接方向尚未确定" }
        check(!closed) { "蓝牙传图准备已取消" }
        check(adapter != null && adapter.isEnabled) { "手机蓝牙未开启" }
        check(adapter.getRemoteDevice(address).bondState == BluetoothDevice.BOND_BONDED) { "请先在系统中配对所选传图设备" }
        if (role == BluetoothRole.WAIT_FOR_CAMERA) {
            server = adapter.listenUsingRfcommWithServiceRecord("ProofTray", UUID.fromString("00001101-0000-1000-8000-00805f9b34fb"))
            if (closed) { server?.close(); error("蓝牙传图准备已取消") }
        }
    }

    fun connect(identity: ByteArray, maximum: Int) {
        require(identity.size == 8)
        sppLength = maximum
        check(adapter != null && adapter.isEnabled) { "手机蓝牙未开启" }
        try {
            val connection = if (role == BluetoothRole.WAIT_FOR_CAMERA) {
                val listener = server ?: error("蓝牙监听尚未准备好")
                try { acceptSelectedCamera(listener) } finally { listener.close(); server = null }
            } else {
                clientSocket(adapter.getRemoteDevice(address)).also {
                    socket = it
                    withSocketDeadline { it.connect() }
                }
            }
            socket = connection
            if (closed) { connection.close(); error("蓝牙传图连接已取消") }
            check(connection.remoteDevice.address.equals(address, true)) { "连接的传图设备与所选相机不一致" }
            Log.i("ProofTray.Bluetooth", "RFCOMM connected; role=$role")
            input = DataInputStream(connection.inputStream)
            val start = ByteArray(17).also { SecureRandom().nextBytes(it); it[0] = 1; identity.copyInto(it, 9) }
            val challenge = withSocketDeadline {
                sendAuthentication(1, start.copyOfRange(1, 17))
                readAuthentication(2)
            }
            val response = NativePtp.pairReply(start, byteArrayOf(2) + challenge)
            val confirmation = withSocketDeadline {
                sendAuthentication(3, ByteArray(8) + response.copyOfRange(9, 17))
                readAuthentication(4)
            }
            Log.i("ProofTray.Bluetooth", "Bluetooth data authentication complete")
            check(!closed) { "蓝牙传图连接已超时" }
            Thread({ readResponses() }, "ProofTray-BT-data").apply { isDaemon = true; start() }
            device = JSONObject(NativePtp.info(command(0x1001), true))
            val values = device.getJSONArray("operations")
            operations = (0 until values.length()).map { values.getInt(it) }.toSet()
            command(0x1002, longArrayOf(1))
            sessionOpened = true
            transaction = 1
            operations = nikonOperations(operations) { op, params -> command(op, params) }
            if (GET_LSS_CONNECTION_CONFIGURATION in operations && MIGRATE_CONNECTION_PATH in operations) {
                val key = NativePtp.pairingKey(start, byteArrayOf(2) + challenge, byteArrayOf(4) + confirmation)
                if (key.size == 8) wifiKey.set(key) else key.fill(0)
                if (closed) wifiKey.getAndSet(null)?.fill(0)
            }
            nikonEventOperation(operations, device.optString("model"))?.let { operation ->
                events.observe {
                    if (sessionOpened && !closed) readEvents(operation)
                }
            }
            Log.i("ProofTray.Bluetooth", "Bluetooth PTP session opened")
        } catch (error: Exception) {
            close()
            if (error is IOException && error !is PtpResponseException) {
                throw BluetoothLinkFailure("蓝牙传图通道建立失败：${error.message}", error)
            }
            throw error
        }
    }

    private fun acceptSelectedCamera(listener: BluetoothServerSocket): BluetoothSocket {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!closed) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            val incoming = listener.accept(remaining.toInt())
            if (address.equals(incoming.remoteDevice.address, ignoreCase = true)) return incoming
            runCatching { incoming.close() }
        }
        throw SocketTimeoutException("等待已配对机身的蓝牙传图连接超时")
    }

    private inline fun <T> withSocketDeadline(block: () -> T): T {
        val alarm = timeout.schedule({ close() }, 30, TimeUnit.SECONDS)
        try { return block() } finally { alarm.cancel(false) }
    }

    private fun clientSocket(device: BluetoothDevice): BluetoothSocket {
        // Some cameras expose the data service on channel 1 without an SPP SDP record. Never relax Android's API restrictions.
        try {
            val method = BluetoothDevice::class.java.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            val connection = method.invoke(device, 1) as BluetoothSocket
            Log.i("ProofTray.Bluetooth", "RFCOMM client using camera channel 1")
            return connection
        } catch (error: ReflectiveOperationException) {
            Log.i("ProofTray.Bluetooth", "Fixed RFCOMM channel unavailable; using SPP discovery (${error.javaClass.simpleName})")
        } catch (_: SecurityException) {
            Log.i("ProofTray.Bluetooth", "Fixed RFCOMM channel restricted; using SPP discovery")
        }
        return device.createInsecureRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805f9b34fb"))
    }

    private fun sendAuthentication(stage: Int, payload: ByteArray) {
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putShort(0xa1a1.toShort())
            .putShort(stage.toShort()).putInt(payload.size).array()
        socket!!.outputStream.apply { write(header); write(payload); flush() }
    }

    private fun readAuthentication(stage: Int): ByteArray {
        val frame = frame()
        check(frame.magic == 0xa2a2 && (frame.kind or (frame.flag shl 8)) == stage && frame.payload.size == 16) {
            "蓝牙传图身份验证阶段 $stage 响应无效"
        }
        return frame.payload
    }

    private fun readEvents(operation: Int) {
        val payload = try { command(operation, timeoutSeconds = nikonCommandSeconds(operation)) }
        catch (_: PtpResponseException) { return }
        nikonEventRecords(operation, payload)?.forEach(::onEvent)
    }

    private fun onEvent(event: NikonEvent) {
        when (event.instruction) {
            NikonInstruction.START_TRANSFER -> {
                transferStopped = false
                if (!inBatch || listRequested) triggers.trySend(true)
            }
            NikonInstruction.END_TRANSFER -> {
                transferStopped = true
                if (!inBatch) triggers.trySend(false)
            }
            else -> if (event.code == 0x4002) triggers.trySend(true)
        }
    }

    fun startAutomatic() {
        check(0x9520 in operations && 0x9521 in operations && (GET_LSS_IMAGE in operations || GET_PARTIAL_SPECIFIC_THUMB in operations) &&
            0x1008 in operations) {
            "相机未报告蓝牙待传列表、小图或文件信息能力"
        }
        profile.newBatch()
        transferStopped = false
        listRequested = false
        inBatch = true
        // An earlier START is covered by the list we are about to request.
        triggers.tryReceive()
        if (!automaticOpen) {
            command(0x9520, longArrayOf(0x11))
            automaticOpen = true
        }
    }

    fun awaitNextBatch() { inBatch = false }

    val canMigrate: Boolean get() = live && !inBatch && !transferStopped && !automaticOpen && wifiKey.get() != null

    /** Claim the authenticated session once. Only the read-only preflight may fall back to BLE. */
    @Synchronized override fun readWifiConfiguration(): CameraWifiSettings? {
        if (!canMigrate) return null
        val key = wifiKey.getAndSet(null) ?: return null
        try {
            val data = command(GET_LSS_CONNECTION_CONFIGURATION)
            return decodeCameraWifiSettings(data) { NativePtp.decryptConnectionField(key, it) }
        } finally { key.fill(0) }
    }

    @Synchronized override fun migrateToWifi() {
        check(live && !inBatch && !automaticOpen && !transferStopped && MIGRATE_CONNECTION_PATH in operations) {
            "蓝牙会话已变化，未请求切换到 Wi-Fi"
        }
        events.close()
        command(MIGRATE_CONNECTION_PATH, longArrayOf(1))
        sessionOpened = false
    }

    fun finishAutomatic() {
        try { command(0x9520, longArrayOf(0x22)) } finally { inBatch = false; automaticOpen = false }
    }

    fun finishSession() {
        if (!sessionOpened || closed) return
        sessionOpened = false
        events.close()
        try { command(0x1003, timeoutSeconds = 2) }
        catch (error: Exception) { Log.i("ProofTray.Bluetooth", "PTP close not acknowledged; closing owned data socket", error) }
    }
    fun objectInfo(handle: Long): JSONObject {
        val budget = NikonImageBudget()
        val data = nikonImageWhenReady(::waitForCamera, budget) { command(0x1008, longArrayOf(handle), budget = budget) }
        return JSONObject(NativePtp.info(data, false))
    }

    fun pendingImages(): BluetoothTransferSelection {
        listRequested = true
        return bluetoothTransferSelection(command(0x9521, longArrayOf(0)))
    }

    fun takeListChange(): Boolean = triggers.tryReceive().getOrNull() == true

    fun imageSize(photo: RemotePhoto, requested: DownloadVariant) = profile.choose(requested, photo.asset.format, operations)

    fun receiveImage(photo: RemotePhoto, preferPartial: Boolean, requested: DownloadVariant): NikonReceivedImage {
        val budget = NikonImageBudget()
        var size = requested
        var retry = false
        while (true) {
            if (size == DownloadVariant.ORIGINAL) {
                if (0x1009 !in operations || photo.asset.format !in setOf(MediaFormat.JPEG, MediaFormat.HEIF) ||
                    photo.asset.sizeBytes !in 1..16L * 1024 * 1024) {
                    throw UnsupportedCameraImage("机身没有可用副本，请通过 Wi-Fi 导入原片")
                }
                val bytes = command(0x1009, longArrayOf(photo.handle), timeoutSeconds = 180, budget = budget)
                if (bytes.size.toLong() != photo.asset.sizeBytes) throw UnsupportedCameraImage("机身原片长度发生变化，请重新确认")
                return NikonReceivedImage(bytes, size)
            }
            try {
                val bytes = portableImage(photo.handle, preferPartial, size == DownloadVariant.CAMERA_JPEG_8MP, budget)
                return NikonReceivedImage(bytes, size)
            } catch (error: PtpResponseException) {
                size = if (size == DownloadVariant.CAMERA_JPEG_8MP && error.receivedBytes == 0L &&
                    error.response in setOf(0x2006, 0x200a, 0x201d, 0xa00f)) DownloadVariant.CAMERA_JPEG
                    else nikonImageFallback(size, retry, error) ?: throw error
                retry = true
            }
        }
    }

    private fun portableImage(handle: Long, preferPartial: Boolean, eightMp: Boolean, budget: NikonImageBudget): ByteArray {
        for (request in nikonPortableCommands(operations, preferPartial, eightMp)) {
            if (eightMp && !profile.supportsEight(request.operation, operations)) continue
            val bytes = try {
                if (request.operation == GET_PARTIAL_SPECIFIC_THUMB) {
                    nikonPartialImage(handle, checkNotNull(request.size), ::waitForCamera, budget) { params ->
                        var total = 0L
                        val fragment = command(request.operation, params, budget = budget) { total = it }
                        NikonImagePart(fragment, total)
                    }
                } else nikonImageWhenReady(::waitForCamera, budget) { command(GET_LSS_IMAGE, request.parameters(handle), budget = budget) }
            } catch (error: PtpResponseException) {
                if (error.response != 0x2005) throw error
                operations = operations - request.operation
                continue
            }
            return bytes
        }
        throw UnsupportedCameraImage("机身未提供可用的蓝牙便携图像")
    }

    private fun waitForCamera(): Boolean {
        Thread.sleep(50)
        return !closed && !transferStopped
    }

    @Synchronized
    private fun command(
        operation: Int, parameters: LongArray = longArrayOf(), timeoutSeconds: Long = 30,
        budget: NikonImageBudget? = null, imageSize: ((Long) -> Unit)? = null
    ): ByteArray {
        check(!closed && parameters.size <= 5) { "蓝牙传图会话已关闭" }
        val timeoutMillis = minOf(timeoutSeconds * 1000L, budget?.remainingMillis() ?: Long.MAX_VALUE)
        val id = transaction
        if (transaction != 0L) transaction++
        val pending = Reply(operation, id)
        reply = pending
        var alarm: ScheduledFuture<*>? = null
        try {
            alarm = timeout.schedule({
                if (reply === pending && pending.result.completeExceptionally(SocketTimeoutException("蓝牙操作 0x${operation.toString(16)} 超时"))) close()
            }, timeoutMillis, TimeUnit.MILLISECONDS)
            val size = 12 + parameters.size * 4
            val packet = ByteBuffer.allocate(8 + size).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(0xa5a5.toShort()).put(1).put(1).putInt(size)
                .putInt(size).putShort(1).putShort(operation.toShort()).putInt(id.toInt())
            parameters.forEach { packet.putInt(it.toInt()) }
            socket!!.outputStream.apply { write(packet.array()); flush() }
            return pending.result.get(timeoutMillis, TimeUnit.MILLISECONDS).also { imageSize?.invoke(pending.imageSize) }
        } catch (error: Exception) {
            val cause = if (error is ExecutionException) error.cause else error
            if (cause is PtpResponseException && cause.receivedBytes == 0L) throw cause
            close()
            val message = "蓝牙操作 0x${operation.toString(16)} 失败：${cause?.message ?: error.message}"
            if (cause is TimeoutException || (cause is IOException && cause !is PtpResponseException)) throw BluetoothLinkFailure(message, cause)
            throw IOException(message, error)
        } finally { alarm?.cancel(false); if (reply === pending) reply = null }
    }

    private fun readResponses() {
        try {
            while (!closed) {
                val frame = frame()
                check(frame.magic == 0xa5a5 && frame.kind in 1..2 && frame.flag in setOf(0, 1, 3)) { "蓝牙数据帧标识无效" }
                val current = reply
                if (frame.flag == 3) throw IOException("相机取消了蓝牙传输")
                if (current?.continuation == true && !(frame.kind == 2 && frame.flag == 1)) {
                    append(current, frame.payload)
                    current.continuation = frame.flag != 1
                    continue
                }
                check(frame.payload.size >= 12) { "蓝牙 PTP 容器不完整" }
                val data = ByteBuffer.wrap(frame.payload).order(ByteOrder.LITTLE_ENDIAN)
                val size = data.int.toLong() and 0xffff_ffffL
                val type = data.short.toInt() and 65535
                val code = data.short.toInt() and 65535
                val id = data.int.toLong() and 0xffff_ffffL
                if (type == 4) {
                    if (data.remaining() % 4 == 0 && data.remaining() <= 20) {
                        onEvent(NikonEvent(code, LongArray(data.remaining() / 4) { data.int.toLong() and 0xffff_ffffL }))
                    }
                    continue
                }
                check(current != null && current.transaction == id) { "蓝牙 PTP 事务号不匹配" }
                if (type == 2) {
                    check(code == current.operation && size in 12..(16L * 1024 * 1024 + 12)) { "蓝牙图片数据长度无效" }
                    current.expected = size - 12
                    append(current, frame.payload.copyOfRange(12, frame.payload.size))
                    current.continuation = frame.flag != 1
                } else {
                    check(type == 3 && size == frame.payload.size.toLong()) { "蓝牙 PTP 响应无效" }
                    if (code != 0x2001 && !nikonSessionAlreadyOpen(current.operation, code)) {
                        current.result.completeExceptionally(PtpResponseException(current.operation, code, current.bytes.size().toLong()))
                    }
                    else {
                        check(current.bytes.size().toLong() == current.expected) { "蓝牙图片尚未接收完整" }
                        if (current.operation == GET_PARTIAL_SPECIFIC_THUMB && data.remaining() >= 8) {
                            current.imageSize = data.getInt(data.position() + 4).toLong() and 0xffff_ffffL
                        }
                        current.result.complete(current.bytes.toByteArray())
                    }
                }
            }
        } catch (error: Exception) { reply?.result?.completeExceptionally(error); close() }
    }

    private fun append(reply: Reply, bytes: ByteArray) {
        check(bytes.size.toLong() <= reply.expected - reply.bytes.size()) { "蓝牙图片超过声明长度" }
        reply.bytes.write(bytes)
    }

    private fun frame(): Frame {
        val header = ByteArray(8).also { input.readFully(it) }
        val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val magic = data.short.toInt() and 65535
        val kind = data.get().toInt() and 255
        val flag = data.get().toInt() and 255
        val count = data.int.toLong() and 0xffff_ffffL
        check(count <= 16L * 1024 * 1024 + 12) { "蓝牙数据帧过大" }
        val payload = ByteArray(count.toInt())
        var offset = 0
        while (offset < payload.size) {
            val length = minOf(sppLength.takeIf { it > 0 } ?: payload.size, payload.size - offset)
            input.readFully(payload, offset, length)
            offset += length
        }
        return Frame(magic, kind, flag, payload)
    }

    override fun close() {
        closed = true
        wifiKey.getAndSet(null)?.fill(0)
        triggers.close()
        events.close()
        runCatching { server?.close() }
        runCatching { socket?.close() }
        reply?.result?.completeExceptionally(IOException("蓝牙传图连接已关闭"))
        timeout.shutdownNow()
    }
}
