package org.prooftray.app.camera

import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal const val CAMERA_INTERFACE = "org.prooftray.app.camera.CameraRuntime"
internal const val OPEN_CAMERA_PIPE = IBinder.FIRST_CALL_TRANSACTION
private const val MAX_FRAME = 16 * 1024 * 1024

/** Binder authenticates the in-app peer and transfers one socket. All blocking I/O runs off the main thread. */
internal class CameraPipe(private val descriptor: ParcelFileDescriptor) : Closeable {
    private val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(descriptor).buffered())
    private val output = DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(descriptor).buffered())
    private val writer = Mutex()
    private val closed = AtomicBoolean()
    val isOpen get() = !closed.get()

    fun read(): JSONObject {
        val length = input.readInt()
        if (length !in 1..MAX_FRAME) throw IOException("相机服务消息长度无效")
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    suspend fun send(value: JSONObject) = writer.withLock {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..MAX_FRAME) throw IOException("相机服务消息过大，请分批操作")
        try {
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        } catch (error: IOException) {
            close()
            throw error
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { Os.shutdown(descriptor.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { descriptor.close() }
    }

    companion object {
        fun connect(binder: IBinder): CameraPipe {
            val pair = ParcelFileDescriptor.createSocketPair()
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CAMERA_INTERFACE)
                data.writeFileDescriptor(pair[1].fileDescriptor)
                check(binder.transact(OPEN_CAMERA_PIPE, data, reply, 0)) { "相机服务版本不匹配" }
                reply.readException()
                return CameraPipe(pair[0])
            } catch (error: Exception) {
                pair[0].close()
                throw error
            } finally {
                pair[1].close()
                data.recycle()
                reply.recycle()
            }
        }
    }
}
