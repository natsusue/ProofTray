package org.prooftray.app.camera

import android.net.Network
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okio.buffer
import okio.sink

internal class PtpPipe(input: InputStream, val output: OutputStream, val setReadTimeoutMillis: (Int) -> Unit) {
    val input = DataInputStream(input)
}

/** Both PTP channels stay on the Android network the user selected, including the physical socket carrying SSH. */
internal class PtpTransport(
    private val network: Network?, private val host: String, private val port: Int, private val access: SonyAccess?, make: CameraMake
) : Closeable {
    private val resources = mutableListOf<Closeable>()
    private val closed = CountDownLatch(1)
    private var ssh: Session? = null

    private val sony = make == CameraMake.SONY || access != null
    private val connectTimeout = if (make == CameraMake.NIKON) 30_000 else 15_000
    private val commandTimeout = if (make == CameraMake.NIKON) NIKON_COMMAND_TIMEOUT_MS else 30_000

    fun open(event: Boolean = false): PtpPipe {
        // Authenticate once. Only a failed PTP connection can be retried, never a rejected host key or password.
        val session = access?.let { ssh ?: authenticate(it) }
        val attempts = when {
            !sony -> 5
            event -> 1
            else -> 4
        }
        var attempt = 0
        while (true) {
            try {
                if (session != null) return forward(session)
                return socketPipe(dial(port))
            } catch (error: IOException) {
                if (++attempt >= attempts || (!sony && error is SocketTimeoutException)) throw error
                if (session != null && (error !is ConnectException || !session.isConnected)) throw error
                if (closed.await(if (sony) 1000L else 300L, TimeUnit.MILLISECONDS)) throw error
            }
        }
    }

    /** One socket attempt on the existing Nikon route. This must never close or rebind the live command channel. */
    fun replacementEvents(): PtpPipe {
        check(!sony)
        return socketPipe(dial(port, 10_000)).also { it.setReadTimeoutMillis(10_000) }
    }

    private fun socketPipe(socket: Socket): PtpPipe {
        socket.soTimeout = commandTimeout
        val sink = socket.sink()
        sink.timeout().timeout(commandTimeout.toLong(), TimeUnit.MILLISECONDS)
        return PtpPipe(socket.getInputStream(), sink.buffer().outputStream()) { millis ->
            socket.soTimeout = millis
            if (millis > 0) sink.timeout().timeout(millis.toLong(), TimeUnit.MILLISECONDS)
        }
    }

    /** One private loopback connection per PTP socket. Retire the listener before attaching the authenticated channel. */
    private fun forward(session: Session): PtpPipe {
        val channel = session.getStreamForwarder("localhost", port) as ChannelDirectTCPIP
        channel.setOrgIPAddress("localhost")
        channel.setOrgPort(port)
        val local = own(Socket())
        var accepted: Socket? = null
        try {
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            val bridge = ServerSocket(0, 1, loopback).use { listener ->
                listener.soTimeout = connectTimeout
                local.tcpNoDelay = true
                local.connect(InetSocketAddress(loopback, listener.localPort), connectTimeout)
                val peer = own(listener.accept())
                accepted = peer
                check(peer.remoteSocketAddress == local.localSocketAddress) { "索尼本机转发连接已变化" }
                peer.apply { tcpNoDelay = true }
            }
            // Open synchronously so an SSH channel refusal remains distinct from a camera InitFail.
            channel.setOutputStream(bridge.getOutputStream())
            val remote = channel.outputStream
            channel.connect(connectTimeout)
            val pipe = socketPipe(local)
            Thread({
                try {
                    val source = bridge.getInputStream()
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = source.read(buffer)
                        if (count == -1) break
                        remote.write(buffer, 0, count)
                        remote.flush()
                    }
                } catch (_: IOException) {
                    // Closing the peer surfaces EOF to the transaction or event reader.
                } finally {
                    retire(bridge)
                    channel.disconnect()
                }
            }, "ProofTray-Sony-forward").apply { isDaemon = true; start() }
            return pipe
        } catch (error: Exception) {
            val refused = error is JSchException && channel.exitStatus == SSH_OPEN_CONNECT_FAILED
            accepted?.let(::retire)
            retire(local)
            channel.disconnect()
            if (refused) throw ConnectException("索尼机身的传图服务尚未就绪").apply { initCause(error) }
            throw error
        }
    }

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

    private fun dial(destination: Int, timeout: Int = connectTimeout): Socket {
        val endpoint = if (network == null) InetSocketAddress(host, destination) else InetSocketAddress(network.getByName(host), destination)
        val socket = own(network?.socketFactory?.createSocket() ?: Socket())
        try {
            socket.soTimeout = commandTimeout
            socket.tcpNoDelay = true
            socket.connect(endpoint, timeout)
            return socket
        } catch (error: Exception) {
            retire(socket)
            throw error
        }
    }

    private fun authenticate(credentials: SonyAccess): Session {
        val client = JSch()
        client.hostKeyRepository = object : HostKeyRepository {
            override fun check(name: String, key: ByteArray): Int =
                if (name == host && credentials.accepts(key)) HostKeyRepository.OK else HostKeyRepository.CHANGED
            override fun add(key: HostKey, ui: UserInfo?) = Unit
            override fun remove(host: String, type: String?) = Unit
            override fun remove(host: String, type: String?, key: ByteArray?) = Unit
            override fun getKnownHostsRepositoryID() = "camera"
            override fun getHostKey(): Array<HostKey> = emptyArray()
            override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
        }
        val session = client.getSession(credentials.user, host, 22)
        synchronized(this) { check(closed.count != 0L) { "相机连接已取消" }; ssh = session }
        session.setSocketFactory(object : SocketFactory {
            override fun createSocket(name: String, port: Int): Socket = dial(port)
            override fun getInputStream(socket: Socket): InputStream = socket.getInputStream()
            override fun getOutputStream(socket: Socket): OutputStream = socket.getOutputStream()
        })
        session.setConfig("StrictHostKeyChecking", "yes")
        session.setConfig("PreferredAuthentications", "keyboard-interactive")
        session.setConfig("MaxAuthTries", "1")
        val password = credentials.password.toByteArray(Charsets.UTF_8)
        try { session.setPassword(password) } finally { password.fill(0) }
        session.userInfo = object : UserInfo, UIKeyboardInteractive {
            override fun getPassphrase(): String? = null
            override fun getPassword(): String = credentials.password
            override fun promptPassword(message: String?) = false
            override fun promptPassphrase(message: String?) = false
            override fun promptYesNo(message: String?) = false
            override fun showMessage(message: String?) = Unit
            override fun promptKeyboardInteractive(destination: String?, name: String?, instruction: String?,
                                                   prompt: Array<out String>, echo: BooleanArray): Array<String>? =
                if (prompt.size == 1 && echo.contentEquals(booleanArrayOf(false))) arrayOf(credentials.password) else null
        }
        try {
            session.connect(connectTimeout)
            session.timeout = 0
        }
        catch (failure: JSchException) {
            val cause = failure.cause
            if (cause is IOException) throw cause
            throw IOException("索尼访问认证失败，请核对机身指纹、配对和访问认证信息", failure)
        }
        return session
    }

    override fun close() {
        val session = synchronized(this) {
            if (closed.count == 0L) return
            closed.countDown()
            resources.forEach { runCatching { it.close() } }
            resources.clear()
            ssh.also { ssh = null }
        }
        if (session != null) runCatching { session.disconnect() }
    }

    private companion object {
        const val SSH_OPEN_CONNECT_FAILED = 2
    }
}
