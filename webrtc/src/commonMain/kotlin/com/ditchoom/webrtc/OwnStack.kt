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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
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
    return WebRtc(scope, config, OwnStack(config, network, { WatchedNetwork.None }, gathering))
}

/** The sessions of this library's own stack, which share [network], the settings and the limit of the connectivity checks. */
internal class OwnStack(
    private val config: WebRtcConfig,
    private val network: IceNetwork,
    /** What [IceRestartPolicy.Automatic] is to watch. Without a default: whoever leaves it out would have no automatic restart, and nothing would say so. */
    internal val system: () -> WatchedNetwork,
    private val gathering: OwnStackGathering,
) : PlatformWebRtc {
    private val own = config.ownStack
    private val limit = CheckLimit()
    private val dtls = PureKotlinDtls(DtlsConfig(bufferFactory = own.bufferFactory))
    private val settings =
        PeerConnectionConfig.Default
            .withIce(own.ice)
            .withSctp(own.sctp)
            .withLostPathPatience(config.lostPathPatience)
            .withGracefulShutdownTimeout(own.gracefulShutdownTimeout)
            .withSecondRoute(own.secondRoute)
            .withAroundVpn(own.aroundVpn)

    /** One for all connections, made when the first of them wants it. */
    private val watch = MutableStateFlow<WatchedNetwork>(WatchedNetwork.None)

    private fun watched(
        scope: CoroutineScope,
        find: () -> WatchedNetwork,
    ): WatchedNetwork {
        if (watch.value == WatchedNetwork.None) {
            when (val found = find()) {
                WatchedNetwork.None -> Unit // a reading that failed may work for the next connection
                is WatchedNetwork.By ->
                    watch.compareAndSet(WatchedNetwork.None, WatchedNetwork.By(sharedMonitor(found.monitor, scope + network.setup)))
            }
        }
        return watch.value
    }

    /** The monitor an application names is watched for all connections at once as well. */
    private fun IceRestartPolicy.shared(scope: CoroutineScope): IceRestartPolicy =
        when (this) {
            IceRestartPolicy.Automatic, IceRestartPolicy.Manual, IceRestartPolicy.OnLostPath -> this
            is IceRestartPolicy.OnNetworkChange ->
                when (val one = watched(scope) { WatchedNetwork.By(monitor) }) {
                    WatchedNetwork.None -> this
                    is WatchedNetwork.By -> IceRestartPolicy.OnNetworkChange(one.monitor)
                }
        }

    override fun close() = network.close()

    override suspend fun close(how: Shutdown) = network.close(how)

    override fun peerConnection(
        scope: CoroutineScope,
        iceServers: List<IceServer>,
    ): NativePeerConnection {
        val shared = settings.withIceRestartPolicy(own.iceRestart.shared(scope))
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
                watched = { watched(scope, system) },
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
