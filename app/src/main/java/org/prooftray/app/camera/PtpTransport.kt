package org.prooftray.app.camera

import android.net.Network
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okio.buffer
import okio.sink

internal class PtpPipe(
    input: InputStream, val output: OutputStream, private val release: () -> Unit = { input.close() }, val setReadTimeoutMillis: (Int) -> Unit
) : Closeable {
    val input = DataInputStream(input)
    override fun close() = release()
}

internal interface PtpTransport : Closeable {
    fun open(event: Boolean = false): PtpPipe
    fun replacementEvents(): PtpPipe = throw IOException("当前传输协议不能单独重建事件通道")
}

/** Nikon and manual standard PTP/IP connections keep the two independent sockets and retry each one separately. */
internal class DirectPtpTransport(
    private val network: Network?, private val host: String, private val port: Int, make: CameraMake
) : PtpTransport {
    private val resources = mutableSetOf<Socket>()
    private val closed = CountDownLatch(1)
    private val connectTimeout = if (make == CameraMake.NIKON) 30_000 else 15_000
    private val commandTimeout = if (make == CameraMake.NIKON) NIKON_COMMAND_TIMEOUT_MS else 30_000

    override fun open(event: Boolean): PtpPipe {
        var attempt = 0
        while (true) {
            try { return dial() }
            catch (error: IOException) {
                if (++attempt >= 5 || error is SocketTimeoutException || closed.await(300, TimeUnit.MILLISECONDS)) throw error
            }
        }
    }

    override fun replacementEvents(): PtpPipe = dial(10_000, 10_000)

    @Synchronized private fun own(socket: Socket): Socket {
        if (closed.count == 0L) {
            runCatching { socket.close() }
            throw IOException("相机连接已取消")
        }
        resources.add(socket)
        return socket
    }

    private fun retire(socket: Socket) {
        synchronized(this) { resources.remove(socket) }
        runCatching { socket.close() }
    }

    private fun dial(timeout: Int = connectTimeout, ioTimeout: Int = commandTimeout): PtpPipe {
        val endpoint = if (network == null) InetSocketAddress(host, port) else InetSocketAddress(network.getByName(host), port)
        val socket = own(network?.socketFactory?.createSocket() ?: Socket())
        try {
            socket.soTimeout = ioTimeout
            socket.tcpNoDelay = true
            socket.connect(endpoint, timeout)
            val sink = socket.sink()
            sink.timeout().timeout(ioTimeout.toLong(), TimeUnit.MILLISECONDS)
            return PtpPipe(socket.getInputStream(), sink.buffer().outputStream(), { retire(socket) }) { millis ->
                socket.soTimeout = millis
                if (millis > 0) sink.timeout().timeout(millis.toLong(), TimeUnit.MILLISECONDS)
            }
        } catch (error: Exception) {
            retire(socket)
            throw error
        }
    }

    @Synchronized override fun close() {
        if (closed.count == 0L) return
        closed.countDown()
        resources.forEach { runCatching { it.close() } }
        resources.clear()
    }
}
