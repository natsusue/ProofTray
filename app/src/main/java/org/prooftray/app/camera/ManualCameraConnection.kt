package org.prooftray.app.camera

import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.prooftray.app.data.PhotoRepository

/** A bare IP has no vendor until GetDeviceInfo. Keep its direct socket and route the identified session once. */
internal class ManualCameraConnection(
    private val host: CameraSessionHost, private val driver: (CameraMake) -> CameraDriver?
) {
    private var lease: WifiLease<CameraEndpoint?>? = null

    fun connect(config: CameraConnection, station: CameraEndpoint?) {
        if (lease?.matches(host, config, station) == true) return
        start(config, station, null)
    }

    private fun start(config: CameraConnection, station: CameraEndpoint?, previous: WifiLease<CameraEndpoint?>?) {
        val attempt = host.begin(CameraMake.OTHER, ConnectionPhase.PHONE_WIFI, recovery = previous?.owner, mode = config.mode)
        lease = previous
        attempt.onRetire = { lease = null }
        attempt.start({ error ->
            val recovery = lease?.takeIf { it.canRecover(host, error) }
            val retain = recovery?.retainedFor(error, host.network) == true
            attempt.failed(error, retain)
            if (recovery != null && (retain || recovery.networkId != null)) start(config, station, recovery)
        }) {
            val deadline = if (previous == null && config.ssid.isNotEmpty() && config.mode == CameraMode.AP) {
                attempt.deadline(180_000, "等待机身热点和传图会话超时")
            } else null
            try {
                val route = if (previous == null) attempt.directRoute(config, station, null) else {
                    delay(1000)
                    attempt.checkRecovery()
                    if (previous.onOriginalRoute(host.network)) previous.route
                    else attempt.directRoute(config, station, attempt.returningRoute(previous))
                }
                open(attempt, route)
            } finally { deadline?.cancel() }
        }
    }

    private suspend fun open(attempt: CameraSession, route: WifiRoute) {
        val config = route.connection
        attempt.progress(ConnectionPhase.PTP, "Wi-Fi 已就绪，正在识别相机")
        var identified: IdentifiedCamera? = null
        val direct = DirectPtpTransport(route.network, route.host, config.port, CameraMake.OTHER)
        val ptp = PtpLink(route.host, config.port, config.mode, direct, attempt::socketFailed, attempt::diagnostic) { link ->
            UnidentifiedPtpSession(link) { make, opened ->
                attempt.checkCurrent()
                val vendor = checkNotNull(driver(make))
                val owner = vendor.identified(attempt, link, route, opened)
                identified = owner
                owner.protocol
            }
        }
        attempt.open(ptp) { ptp.connect(host.identities.initiator(config)) }
        attempt.resetBrowser()
        attempt.locked {
            val owner = identified
            if (owner != null) {
                lease = null
                owner.publish()
                return@locked
            }
            val routeId = host.network.routeId(route.binding)
            val identity = attempt.verifyCamera(null, null)
            lease = WifiLease(route, null, identity, routeId)
            val session = attempt.publish(identity, config.mode)
            val receiver = CameraObjectReceiver(host, host.settings, PhotoRepository.get(host.context), attempt::report)
            attempt.watch(session) {
                host.settings.state.map { it.originalWifiPolicy() }.distinctUntilChanged().collectLatest { policy ->
                    if (policy != null) receiver.run(session, policy) else attempt.report(false, "自动导入未开启")
                }
            }
            host.refreshBrowser()
        }
    }
}

/** A standard handshake may identify the make either before or after opening a standard session. */
private class UnidentifiedPtpSession(
    link: PtpLink, private val resolve: (CameraMake, Boolean) -> PtpSession
) : PtpSession(link, CameraMake.OTHER) {
    private var responder: ByteArray? = null

    override fun responder(ack: ByteArray, identity: UUID) { responder = ack.copyOf(minOf(20, ack.size)) }

    override suspend fun open(identity: UUID) {
        val selected = synchronized(lock) {
            identifyBeforeSession()
            val opened = detected() == CameraMake.OTHER
            if (opened) {
                openStandardSession(SecureRandom().nextInt(Int.MAX_VALUE).toLong() + 1)
                link.readDevice()
            }
            val make = detected()
            if (make == CameraMake.OTHER) null else {
                link.identify { resolve(make, opened) }.also { session -> responder?.let { session.responder(it, identity) } }
            }
        }
        selected?.open(identity)
    }

    private fun detected(): CameraMake = if (link.identified) ptpCameraMake(device.optString("manufacturer"), device.optInt("vendor"))
        else CameraMake.OTHER
}
