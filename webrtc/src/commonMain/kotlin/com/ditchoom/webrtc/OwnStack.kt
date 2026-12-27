package com.ditchoom.webrtc

import com.ditchoom.transport.Shutdown
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.CheckLimit
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.IceServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a session of this library's own stack gathers. */
@InternalWebRtcApi
public fun interface OwnStackGathering {
    public fun policy(
        iceServers: List<IceServer>,
        offer: CandidateOffer,
        notice: (IceGatheringNotice) -> Unit,
    ): IceGatheringPolicy
}

/** What [webRtc] answers, over any [network]: how the test kit has the same entry as an application. */
@InternalWebRtcApi
public fun webRtcOver(
    network: IceNetwork,
    scope: CoroutineScope,
    gathering: OwnStackGathering,
    configure: WebRtcConfig.Builder.() -> Unit = {},
): WebRtc {
    val config = WebRtcConfig.Builder().apply(configure).build()
    return WebRtc(scope, config, OwnStack(config, network, gathering))
}

/** The sessions of this library's own stack, which share [network], the settings and the limit of the connectivity checks. */
internal class OwnStack(
    private val config: WebRtcConfig,
    private val network: IceNetwork,
    private val gathering: OwnStackGathering,
) : PlatformWebRtc {
    private val own = config.ownStack
    private val limit = CheckLimit()
    private val dtls = PureKotlinDtls(DtlsConfig(bufferFactory = own.bufferFactory))
    private val shared =
        PeerConnectionConfig.Default
            .withIce(own.ice)
            .withSctp(own.sctp)
            .withIceRestartPolicy(own.iceRestart)
            .withLostPathPatience(config.lostPathPatience)
            .withGracefulShutdownTimeout(own.gracefulShutdownTimeout)

    override fun close() = network.close()

    override suspend fun close(how: Shutdown) = network.close(how)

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
                gathering = gathering.policy(iceServers, config.candidates, notice),
                dtls = dtls,
                config =
                    when (own.hostNames) {
                        HostNames.Off -> shared
                        HostNames.ResolvedOnly -> shared.withMdnsResolver(names)
                        HostNames.Published -> shared.withMdnsResolver(names).withMdnsAdvertising(MdnsAdvertisePolicy.Advertise(names))
                    },
                limit = limit,
            )
        names.belongTo(session)
        session.makeCertificate()
        // A session has a loop of its own only from its first description on, and before that it ends with the scope as well. Unconfined, because
        // the scope's own thread may be waiting for exactly this: `runBlocking { webRtc.close() }`.
        scope.launch(
            Dispatchers.Unconfined, // UnseamedEntropy: see above
            CoroutineStart.UNDISPATCHED,
        ) {
            try {
                session.awaitEnd()
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { session.close() }
                throw cancelled
            }
            session.giveBack() // and what is unread goes when the scope does or the application closes it
        }
        return session
    }
}
