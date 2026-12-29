package org.prooftray.app.camera.sony

import android.net.DnsResolver
import android.net.Network
import android.os.CancellationSignal
import android.os.SystemClock
import java.io.IOException
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import okio.source
import org.prooftray.app.camera.CameraEndpoint
import org.prooftray.app.camera.CameraMake
import org.prooftray.app.camera.CameraNetwork
import org.prooftray.app.camera.WifiRouteId
import org.prooftray.app.camera.WifiSelection
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

private const val SONY_IMAGING_SERVICE = "urn:schemas-sony-com:service:DigitalImaging:1"
private const val DESCRIPTION_LIMIT = 256L * 1024
private const val SEARCH_INTERVAL_MS = 3000L
private const val DESCRIPTION_TIMEOUT_MS = 30_000

internal data class SonyLanCamera(
    val id: UUID, val name: String, val host: String, val service: URI? = null, val info: SonyDescription? = null
)
private data class DescriptionLocation(val address: Inet4Address, val uri: URI)

internal fun sonyDescriptionLocation(response: String, sender: String): URI? {
    val lines = response.lineSequence()
    if (!lines.first().startsWith("HTTP/1.1 200 ")) return null
    val location = lines.drop(1).takeWhile { it.isNotBlank() }.firstOrNull { it.substringBefore(':').equals("LOCATION", true) }
        ?.substringAfter(':')?.trim() ?: return null
    val uri = runCatching { URI(location) }.getOrNull() ?: return null
    val host = uri.host ?: return null
    if (host != sender && (host.all { it.isDigit() || it == '.' } || ':' in host)) return null
    return uri.takeIf { it.scheme.equals("http", true) && it.rawUserInfo == null && it.rawFragment == null && (it.port == -1 || it.port in 1..65535) }
}

internal fun sonyLanCamera(xml: String, host: String, location: URI? = null): SonyLanCamera? {
    if (xml.contains("<!DOCTYPE", ignoreCase = true)) return null
    val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
    parser.setEntityResolver { _, _ -> throw SAXException("Unexpected external entity in camera description") }
    parser.setErrorHandler(DefaultHandler())
    val root = try { parser.parse(InputSource(StringReader(xml.removePrefix("\uFEFF")))).documentElement } catch (_: SAXException) { return null }
    fun Element.children(tag: String) = (0 until childNodes.length).asSequence().mapNotNull { childNodes.item(it) as? Element }
        .filter { it.localName == tag }
    val device = root.children("device").firstOrNull() ?: return null
    val service = device.children("serviceList").flatMap { it.children("service") }.firstOrNull { entry ->
        entry.children("serviceType").any { it.textContent.trim().equals(SONY_IMAGING_SERVICE, true) }
    } ?: return null
    val path = service.children("SCPDURL").firstOrNull()?.textContent?.trim().orEmpty()
    val descriptor = if (location == null || path.isEmpty()) null else runCatching { location.resolve(path) }.getOrNull()?.takeIf {
        it.scheme.equals("http", true) && it.rawAuthority.equals(location.rawAuthority, true) && it.rawFragment == null && it.rawUserInfo == null
    }
    fun field(tag: String) = device.children(tag).firstOrNull()?.textContent?.trim().orEmpty()
    val udn = field("UDN")
    if (!udn.startsWith("uuid:", true)) return null
    val id = runCatching { UUID.fromString(udn.substring(5)) }.getOrNull()?.takeIf(UUID::isSonyDeviceId) ?: return null
    val inline = if (xml.contains("X_")) sonyDescription(xml.toByteArray(), SonyDescriptionFile.DEVICE) else null
    return SonyLanCamera(id, field("friendlyName").ifBlank { field("modelName").ifBlank { "Sony α" } }, host, descriptor, inline)
}

private suspend fun Network.resolvesToResponder(host: String, sender: Inet4Address): Boolean {
    if (host == sender.hostAddress) return true
    return suspendCancellableCoroutine { waiting ->
        val cancellation = CancellationSignal()
        waiting.invokeOnCancellation { cancellation.cancel() }
        val callback = object : DnsResolver.Callback<List<InetAddress>> {
            override fun onAnswer(answer: List<InetAddress>, rcode: Int) = waiting.resume(rcode == 0 && sender in answer)
            override fun onError(error: DnsResolver.DnsException) = waiting.resume(false)
        }
        DnsResolver.getInstance().query(this, host, DnsResolver.FLAG_EMPTY, Runnable::run, cancellation, callback)
    }
}

/** Read the camera's local HTTP description on its Wi-Fi socket, with no proxy or redirects. */
private suspend fun loadDescription(network: Network, location: DescriptionLocation): String? = coroutineScope {
    val uri = location.uri
    if (!network.resolvesToResponder(uri.host, location.address)) return@coroutineScope null
    network.socketFactory.createSocket().use { socket ->
        val closer = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { socket.close() } }
        try {
            socket.connect(InetSocketAddress(location.address, if (uri.port == -1) 80 else uri.port), DESCRIPTION_TIMEOUT_MS)
            socket.soTimeout = DESCRIPTION_TIMEOUT_MS
            val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
            val request = "GET $path HTTP/1.1\r\nHost: ${uri.rawAuthority}\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            val source = socket.source().buffer()
            source.timeout().deadline(DESCRIPTION_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            readSonyDescriptionBody(source)
        } finally { closer.cancel() }
    }
}

/** The last six bytes identify the same interface across the BLE network UUID and UPnP UDN namespaces. */
internal fun sonyNetworkMatches(expected: UUID, advertised: UUID): Boolean {
    val mask = 0x0000_ffff_ffff_ffffL
    val address = expected.leastSignificantBits and mask
    return expected == advertised || (address != 0L && address == (advertised.leastSignificantBits and mask))
}

/** Match the camera on shared Wi-Fi. Direct connections already select the camera's SSID and BSSID. */
internal suspend fun findSonyCamera(network: Network, id: UUID?): SonyLanCamera =
    withTimeoutOrNull(30_000) { discoverSonyCameras(network, id).first() }
        ?: throw IOException("未收到所选索尼机身的设备描述，请检查相机 Wi-Fi 和网络隔离设置")

internal suspend fun SonyLanCamera.readCapabilities(network: Network): SonyDescription {
    val path = service?.takeIf { it.port == SonyService.HTTP.port }?.let {
        it.rawPath.ifEmpty { "/" } + (it.rawQuery?.let { query -> "?$query" } ?: "")
    }
    val device = SonyDescription(deviceId = id, hasDevice = true, imagingPath = path)
    val known = info?.let(device::merge) ?: device
    if (!known.needsImaging(SonyEntry.PAIRED)) return known
    val uri = service ?: return known
    val address = InetAddress.getByName(host) as? Inet4Address ?: return known
    val xml = try { loadDescription(network, DescriptionLocation(address, uri)) } catch (_: IOException) { null } ?: return known
    val imaging = try { sonyDescription(xml.toByteArray(), SonyDescriptionFile.IMAGING) }
    catch (_: SAXException) { return known }
    catch (_: IllegalArgumentException) { return known }
    return known.merge(imaging)
}

internal fun readSonyDescriptionBody(source: BufferedSource): String? {
    if (source.readUtf8LineStrict(1024).split(' ').getOrNull(1) != "200") return null
    var chunked = false
    var length: Long? = null
    var headerBytes = 0L
    while (headerBytes < 16384) {
        val line = source.readUtf8LineStrict(4096)
        headerBytes += line.length + 2L
        if (line.isEmpty()) break
        val value = line.substringAfter(':', "").trim()
        when (line.substringBefore(':').lowercase()) {
            "content-length" -> length = value.toLongOrNull()?.takeIf { it in 0..DESCRIPTION_LIMIT } ?: return null
            "transfer-encoding" -> if (value.equals("chunked", true)) chunked = true else return null
        }
    }
    if (headerBytes >= 16384) return null
    val body = Buffer()
    if (chunked) {
        while (true) {
            val size = source.readUtf8LineStrict(128).substringBefore(';').trim().toLongOrNull(16) ?: return null
            if (size == 0L) break
            if (size !in 1..DESCRIPTION_LIMIT - body.size) return null
            source.readFully(body, size)
            if (source.readUtf8LineStrict(2).isNotEmpty()) return null
        }
    } else if (length != null) source.readFully(body, length)
    else {
        while (body.size <= DESCRIPTION_LIMIT && source.read(body, 8192) != -1L) { /* A close-delimited response. */ }
        if (body.size > DESCRIPTION_LIMIT) return null
    }
    return body.readUtf8()
}

internal fun discoverSonyCameras(network: Network, expected: UUID?): Flow<SonyLanCamera> = channelFlow {
    val locations = Channel<DescriptionLocation>(32)
    val loading = ConcurrentHashMap.newKeySet<URI>()
    val failures = ConcurrentHashMap<URI, Int>()
    val rescan = AtomicBoolean()
    repeat(4) {
        launch {
            for (location in locations) {
                val reminder = launch { delay(5000); rescan.set(true) }
                var recognized = false
                try {
                    val xml = loadDescription(network, location) ?: continue
                    val host = location.address.hostAddress ?: continue
                    val camera = sonyLanCamera(xml, host, location.uri) ?: continue
                    if (expected != null && !sonyNetworkMatches(expected, camera.id)) {
                        recognized = true
                        continue
                    }
                    val info = camera.readCapabilities(network)
                    // An incomplete description can become usable on a later response within the same search.
                    val supported = info.supportsControl
                    recognized = supported != null
                    if (supported == true) send(camera.copy(info = info))
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                } catch (_: SAXException) {
                    // Ignore a malformed advertisement without cancelling the other responders.
                } catch (_: IllegalArgumentException) {
                    // The responder did not supply a usable camera description.
                } catch (_: IllegalStateException) {
                    currentCoroutineContext().ensureActive()
                    // A responder whose DD and DID identities disagree cannot represent the requested camera.
                } finally {
                    reminder.cancel()
                    // Limit accelerated searches, not the camera's chances to become ready within this discovery window.
                    if (recognized) failures.remove(location.uri)
                    else if (failures.size < 128) {
                        val attempts = failures.merge(location.uri, 1) { count, _ -> count + 1 } ?: 1
                        if (attempts < 3) rescan.set(true)
                    }
                    loading.remove(location.uri)
                }
            }
        }
    }
    try {
        val group = InetAddress.getByName("239.255.255.250")
        val query = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: ssdp:all\r\n\r\n"
            .toByteArray(Charsets.US_ASCII)
        DatagramSocket(null).use { socket ->
            network.bindSocket(socket)
            socket.bind(InetSocketAddress(0))
            socket.soTimeout = 300
            val buffer = ByteArray(4096)
            val packet = DatagramPacket(buffer, buffer.size)
            val seen = mutableSetOf<URI>()
            var nextSearch = 0L
            var lastSearch = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val now = SystemClock.elapsedRealtime()
                if (now >= nextSearch || (now - lastSearch >= 1000 && rescan.get())) {
                    rescan.set(false)
                    socket.send(DatagramPacket(query, query.size, group, 1900))
                    lastSearch = now
                    nextSearch = now + SEARCH_INTERVAL_MS
                    seen.clear()
                }
                packet.length = buffer.size
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                val address = packet.address as? Inet4Address ?: continue
                val host = address.hostAddress ?: continue
                if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isMulticastAddress) continue
                val uri = sonyDescriptionLocation(String(buffer, 0, packet.length, Charsets.US_ASCII), host) ?: continue
                if (seen.size >= 64 || !seen.add(uri) || !loading.add(uri)) continue
                if (!locations.trySend(DescriptionLocation(address, uri)).isSuccess) loading.remove(uri)
            }
        }
    } finally { locations.close() }
}.flowOn(Dispatchers.IO)

/** Reuse an existing Sony SSID even on local-only Wi-Fi. A visible conflicting BSSID is never a match. */
internal fun <T : Any> selectSonyWifi(expected: WifiRouteId, candidates: List<Pair<T, WifiRouteId>>, active: T?): T? {
    val exact = candidates.filter { expected.matches(it.second) }
    if (exact.isNotEmpty()) return exact.singleOrNull()?.first ?: exact.firstOrNull { it.first == active }?.first
    val sameName = candidates.singleOrNull { it.second.ssid == expected.ssid } ?: return null
    return sameName.first.takeUnless { expected.conflicts(sameName.second) }
}

internal suspend fun CameraNetwork.matchingSonyWifi(ssid: String, bssid: String? = null, sharedLan: Boolean = false): WifiSelection? {
    val expected = WifiRouteId(ssid, bssid)
    return selectWifi(expected) { visible, active -> selectSonyWifi(expected, visible, if (sharedLan) active else null) }
}

internal suspend fun CameraNetwork.findSony(network: Network, id: UUID?): SonyLanCamera {
    val lock = acquireMulticast()
    return try { findSonyCamera(network, id) } finally { releaseMulticast(lock) }
}

/** A matching address may propose a candidate for the user to verify. It never identifies a record to revoke. */
internal suspend fun CameraNetwork.sonyPairingCandidate(network: Network, address: String, expected: UUID?): SonyLanCamera? {
    val lock = acquireMulticast()
    return try {
        withTimeoutOrNull(30_000) {
            discoverSonyCameras(network, expected).first { it.host == address && it.info?.pairingRequired == true }
        }
    } finally { releaseMulticast(lock) }
}

internal suspend fun CameraNetwork.discoverSony(found: (CameraEndpoint) -> Unit) {
    val lock = acquireMulticast()
    try {
        withTimeoutOrNull(30_000) {
            val route = wifi()
            discoverSonyCameras(route, expected = null).collect { camera ->
                found(CameraEndpoint(camera.name, camera.host, make = CameraMake.SONY,
                    sonyId = camera.id, description = camera.service, network = route, sonyInfo = camera.info))
            }
        }
    } finally { releaseMulticast(lock) }
}
