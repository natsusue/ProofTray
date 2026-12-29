package org.prooftray.app.camera.sony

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
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okio.buffer
import okio.source
import org.prooftray.app.camera.PtpPipe
import org.prooftray.app.camera.PtpTransport
import org.xml.sax.SAXException

private const val SONY_CONNECT_MS = 30_000
private const val SONY_IO_MS = 30_000
private const val SSH_OPEN_CONNECT_FAILED = 2
internal enum class SonyService(val port: Int) { HTTP(8080), PTP(15740), STREAM(60152) }

/** One route, one authenticated SSH session and one selector shared by all Sony services. */
internal class SonyTransport(
    private val network: Network?, private val host: String, private val port: Int, private val access: SonyAccess?
) : PtpTransport {
    private val closed = CountDownLatch(1)
    private val setup = Any()
    private val resources = mutableSetOf<Closeable>()
    private var loop: SonySocketLoop? = null
    @Volatile private var ssh: Session? = null
    private var forwards: Map<SonyService, Forward> = emptyMap()

    private fun endpoint(destination: Int) = if (network == null) InetSocketAddress(host, destination)
        else InetSocketAddress(network.getByName(host), destination)

    private fun sockets(): SonySocketLoop = synchronized(setup) {
        if (closed.count == 0L) throw SocketException("索尼传图会话已关闭")
        loop?.let { return@synchronized it }
        val sockets = own(SonySocketLoop())
        if (access != null) {
            val session = authenticate(access)
            // Reserve the three local destinations as one unit. Only an in-process open can attach a camera channel.
            forwards = SonyService.entries.associateWith { service ->
                Forward(session, if (service == SonyService.PTP) port else service.port)
            }
        }
        loop = sockets
        sockets
    }

    override fun open(event: Boolean): PtpPipe {
        val sockets = sockets() // Authentication and host-key checks never enter the TCP retry loop.
        var attempt = 0
        while (true) {
            try { return openService(sockets, SonyService.PTP) }
            catch (error: IOException) {
                if (event || ++attempt >= 4 || closed.count == 0L) throw error
                if (access != null && (error !is ConnectException || ssh?.isConnected != true)) throw error
                if (closed.await(1000, TimeUnit.MILLISECONDS)) throw error
            }
        }
    }

    fun openService(service: SonyService): PtpPipe = openService(sockets(), service)

    /** Only retry the camera's own advertised HTTP service. Missing DID fields can still be fetched over PTP. */
    fun imagingViaSsh(known: SonyDescription): SonyDescription {
        val path = known.imagingPath ?: return known
        if (access == null || !known.needsImaging(SonyEntry.PAIRED)) return known
        if (!path.startsWith('/') || path.startsWith("//") || path.any(Char::isISOControl)) return known
        val sockets = sockets()
        val document = try {
            openService(sockets, SonyService.HTTP).use { pipe ->
                val request = "GET $path HTTP/1.1\r\nHost: localhost:8080\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
                pipe.output.write(request.toByteArray(Charsets.US_ASCII))
                pipe.output.flush()
                readSonyDescriptionBody(pipe.input.source().buffer())
            }
        } catch (error: IOException) {
            if (closed.count == 0L || ssh?.isConnected != true) throw error
            null
        } ?: return known
        val imaging = try { sonyDescription(document.toByteArray(), SonyDescriptionFile.IMAGING) }
        catch (_: SAXException) { return known }
        catch (_: IllegalArgumentException) { return known }
        return known.merge(imaging)
    }

    private fun openService(sockets: SonySocketLoop, service: SonyService): PtpPipe {
        if (closed.count == 0L) throw SocketException("索尼网络会话已结束")
        if (access != null) return forwards.getValue(service).open(sockets)
        val destination = if (service == SonyService.PTP) port else service.port
        return sockets.connect(endpoint(destination), SONY_CONNECT_MS) { socket -> network?.bindSocket(socket) }.pipe(SONY_IO_MS)
    }

    /** Loopback listeners never forward unsolicited clients. The peer must be the exact socket just opened by this owner. */
    private inner class Forward(private val session: Session, private val destination: Int) {
        private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private val listener = own(ServerSocket(0, 4, loopback)).apply { soTimeout = SONY_CONNECT_MS }

        @Synchronized fun open(sockets: SonySocketLoop): PtpPipe {
            val local = sockets.connect(InetSocketAddress(loopback, listener.localPort), SONY_CONNECT_MS)
            var accepted: Socket? = null
            var opened: ChannelDirectTCPIP? = null
            try {
                val peer = own(listener.accept())
                accepted = peer
                check(peer.remoteSocketAddress == local.localAddress) { "索尼本机转发连接已变化" }
                peer.tcpNoDelay = true
                val channel = session.getStreamForwarder("localhost", destination) as ChannelDirectTCPIP
                opened = channel
                channel.setOrgIPAddress("localhost")
                channel.setOrgPort(listener.localPort)
                channel.setOutputStream(peer.getOutputStream())
                val remote = channel.outputStream
                // Keep channel refusal synchronous so a busy PTP port can retry without repeating SSH authentication.
                channel.connect(SONY_CONNECT_MS)
                Thread({
                    try {
                        val source = peer.getInputStream()
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            remote.write(buffer, 0, count)
                            remote.flush()
                        }
                    } catch (_: IOException) {
                        // Closing the peer signals EOF to the selector.
                    } finally {
                        retire(peer)
                        channel.disconnect()
                    }
                }, "ProofTray-Sony-forward").apply { isDaemon = true; start() }
                return local.pipe(SONY_IO_MS)
            } catch (error: Exception) {
                val refused = error is JSchException && opened?.exitStatus == SSH_OPEN_CONNECT_FAILED
                accepted?.let(::retire)
                local.close()
                opened?.disconnect()
                if (refused) throw ConnectException("索尼机身的网络服务尚未就绪").apply { initCause(error) }
                if (error is JSchException) throw IOException("索尼机身未接受端口转发", error)
                throw error
            }
        }
    }

    @Synchronized private fun <T : Closeable> own(resource: T): T {
        if (closed.count == 0L) {
            runCatching { resource.close() }
            throw SocketException("索尼网络会话已结束")
        }
        resources.add(resource)
        return resource
    }

    private fun retire(resource: Closeable) {
        synchronized(this) { resources.remove(resource) }
        runCatching { resource.close() }
    }

    private fun dialSsh(destination: Int): Socket {
        val socket = own(network?.socketFactory?.createSocket() ?: Socket())
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = SONY_IO_MS
            socket.connect(endpoint(destination), SONY_CONNECT_MS)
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
            override fun createSocket(name: String, port: Int): Socket = dialSsh(port)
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
            session.connect(SONY_CONNECT_MS)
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
        val (pending, session) = synchronized(this) {
            if (closed.count == 0L) return
            closed.countDown()
            val pending = resources.toList()
            resources.clear()
            pending to ssh.also { ssh = null }
        }
        pending.forEach { runCatching { it.close() } }
        if (session != null) runCatching { session.disconnect() }
    }
}
