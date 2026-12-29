package org.prooftray.app.camera.sony

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.prooftray.app.camera.PtpPipe

/** One selector per Sony connection. Command reads never block event reads or event-channel probe replies. */
internal class SonySocketLoop : Closeable {
    private class Operation(val buffer: ByteBuffer?, val done: CompletableFuture<Int> = CompletableFuture())

    private val selector = Selector.open()
    private val changes = ConcurrentLinkedQueue<Connection>()
    private val channels = mutableSetOf<Connection>()
    @Volatile private var stopped = false

    init {
        Thread(::process, "ProofTray-Sony-IO").apply { isDaemon = true; start() }
    }

    fun connect(address: InetSocketAddress, timeoutMillis: Int, bind: (Socket) -> Unit = {}): Connection {
        val channel = SocketChannel.open()
        val connection = Connection(channel)
        try {
            synchronized(this) {
                if (stopped) throw SocketException("索尼网络会话已关闭")
                channels.add(connection)
            }
            channel.configureBlocking(false)
            val socket = channel.socket()
            bind(socket)
            socket.tcpNoDelay = true
            if (!channel.connect(address)) connection.awaitConnect(timeoutMillis)
            return connection
        } catch (error: Exception) {
            connection.close()
            throw error
        }
    }

    inner class Connection internal constructor(private val channel: SocketChannel) : Closeable {
        private val operations = mutableMapOf<Int, Operation>()
        private var key: SelectionKey? = null
        private var ended: IOException? = null
        @Volatile private var readTimeout = 0
        val localAddress: SocketAddress get() = channel.socket().localSocketAddress

        fun awaitConnect(timeoutMillis: Int) {
            submit(SelectionKey.OP_CONNECT, null, timeoutMillis)
        }

        /** Keep the wire codec synchronous, with a single outstanding operation per direction and bounded buffering. */
        fun pipe(timeoutMillis: Int): PtpPipe {
            readTimeout = timeoutMillis
            val source = object : InputStream() {
                override fun read(): Int {
                    val byte = ByteArray(1)
                    return if (read(byte, 0, 1) < 0) -1 else byte[0].toInt() and 255
                }

                override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                    if (count == 0) return 0
                    return submit(SelectionKey.OP_READ, ByteBuffer.wrap(bytes, offset, count), readTimeout)
                }

                override fun close() = this@Connection.close()
            }
            val sink = object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

                override fun write(bytes: ByteArray, offset: Int, count: Int) {
                    if (count > 0) submit(SelectionKey.OP_WRITE, ByteBuffer.wrap(bytes, offset, count), timeoutMillis)
                }

                override fun close() = this@Connection.close()
            }
            return PtpPipe(BufferedInputStream(source, 64 * 1024), BufferedOutputStream(sink)) { readTimeout = it }
        }

        private fun submit(kind: Int, buffer: ByteBuffer?, timeoutMillis: Int): Int {
            val operation = Operation(buffer)
            synchronized(this) {
                ended?.let { throw it }
                if (stopped) throw SocketException("索尼网络会话已关闭")
                check(kind !in operations) { "同一索尼通道存在重叠的读写请求" }
                operations[kind] = operation
                changes.add(this)
                selector.wakeup()
            }
            try {
                return if (timeoutMillis == 0) operation.done.get() else operation.done.get(timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                val error = SocketTimeoutException("索尼网络通道等待超时")
                fail(error)
                throw error
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                val error = InterruptedIOException("索尼网络操作已取消")
                fail(error)
                throw error
            } catch (error: ExecutionException) {
                throw (error.cause as? IOException ?: IOException("索尼网络读写失败", error))
            }
        }

        /** Called only by the selector thread. Partially written buffers retain their position until the next writable event. */
        @Synchronized fun processReady(ready: Int) {
            if (ended != null) return
            try {
                if (ready and SelectionKey.OP_CONNECT != 0 && channel.finishConnect()) complete(SelectionKey.OP_CONNECT, 0)
                if (ready and SelectionKey.OP_READ != 0) {
                    val buffer = operations[SelectionKey.OP_READ]?.buffer
                    if (buffer != null) {
                        val count = channel.read(buffer)
                        if (count != 0) complete(SelectionKey.OP_READ, count)
                        if (count < 0) {
                            fail(EOFException("索尼机身已结束网络连接"))
                            return
                        }
                    }
                }
                if (ready and SelectionKey.OP_WRITE != 0) {
                    val buffer = operations[SelectionKey.OP_WRITE]?.buffer
                    if (buffer != null) {
                        channel.write(buffer)
                        if (!buffer.hasRemaining()) complete(SelectionKey.OP_WRITE, 0)
                    }
                }
                val interest = operations.keys.fold(0) { flags, kind -> flags or kind }
                val registered = key
                if (registered == null) key = channel.register(selector, interest, this) else registered.interestOps(interest)
            } catch (error: Exception) {
                fail(error as? IOException ?: IOException("索尼通道已失效", error))
            }
        }

        private fun complete(kind: Int, result: Int) {
            operations.remove(kind)?.done?.complete(result)
        }

        @Synchronized fun fail(error: IOException) {
            if (ended != null) return
            ended = error
            key?.cancel()
            runCatching { channel.close() }
            operations.values.forEach { it.done.completeExceptionally(error) }
            operations.clear()
            synchronized(this@SonySocketLoop) { channels.remove(this) }
            selector.wakeup()
        }

        override fun close() = fail(SocketException("索尼网络通道已关闭"))
    }

    private fun process() {
        try {
            while (!stopped) {
                while (true) {
                    val changed = changes.poll() ?: break
                    changed.processReady(0)
                }
                if (stopped) break
                selector.select()
                val ready = selector.selectedKeys().iterator()
                while (ready.hasNext()) {
                    val key = ready.next()
                    ready.remove()
                    val connection = key.attachment() as Connection
                    val flags = try { key.readyOps() } catch (_: java.nio.channels.CancelledKeyException) { continue }
                    connection.processReady(flags)
                }
            }
        } catch (error: Exception) {
            shutdown(error as? IOException ?: IOException("索尼网络事件循环已停止", error))
        } finally {
            runCatching { selector.close() }
        }
    }

    private fun shutdown(error: IOException) {
        val pending = synchronized(this) {
            if (stopped) return
            stopped = true
            channels.toList()
        }
        selector.wakeup()
        pending.forEach { it.fail(error) }
        changes.clear()
    }

    override fun close() = shutdown(SocketException("索尼网络会话已关闭"))
}
