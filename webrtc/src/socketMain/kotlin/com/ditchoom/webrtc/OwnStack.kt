package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.ice.systemIceGathering
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal actual fun platformWebRtc(config: WebRtcConfig): Platform =
    Platform.Has(OwnStack(config, UdpIceNetwork(config.ownStack.bufferFactory)))

/** The sessions of this library's own stack, which share [network] and the settings. */
internal class OwnStack(
    private val config: WebRtcConfig,
    private val network: IceNetwork,
) : PlatformWebRtc {
    private val own = config.ownStack
    private val dtls = PureKotlinDtls(DtlsConfig(bufferFactory = own.bufferFactory))
    private val shared =
        PeerConnectionConfig.Default
            .withIce(own.ice)
            .withSctp(own.sctp)
            .withIceRestartPolicy(own.iceRestart)
            .withLostPathPatience(config.lostPathPatience)
            .withGracefulShutdownTimeout(own.gracefulShutdownTimeout)

    override fun peerConnection(
        scope: CoroutineScope,
        iceServers: List<IceServer>,
    ): NativePeerConnection {
        val names = SessionNames(scope, network, own.bufferFactory)
        lateinit var session: NativePeerConnection
        val notice: (IceGatheringNotice) -> Unit = { session.noticed(it) }
        session =
            NativePeerConnection(
                scope = scope,
                network = network,
                gathering = systemIceGathering(iceServers, config.candidates, onNotice = notice),
                dtls = dtls,
                config =
                    when (own.hostNames) {
                        HostNames.Off -> shared
                        HostNames.ResolvedOnly -> shared.withMdnsResolver(names)
                        HostNames.Published -> shared.withMdnsResolver(names).withMdnsAdvertising(MdnsAdvertisePolicy.Advertise(names))
                    },
            )
        names.belongTo(session)
        // A session has a loop of its own only from its first description on, and before that it ends with the scope as well.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                session.awaitEnd()
            } finally {
                withContext(NonCancellable) { session.close() }
            }
        }
        return session
    }
}
