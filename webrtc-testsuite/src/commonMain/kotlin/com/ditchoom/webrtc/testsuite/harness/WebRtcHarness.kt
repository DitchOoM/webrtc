@file:OptIn(ExperimentalCoroutinesApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.testsuite.harness

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.readText
import com.ditchoom.datagramsim.ImpairedIceNetwork
import com.ditchoom.datagramsim.NatSite
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ExternalRtcPeerConnectionImplementation
import com.ditchoom.webrtc.IceTrickle
import com.ditchoom.webrtc.NativePeerConnection
import com.ditchoom.webrtc.PeerConnectionConfig
import com.ditchoom.webrtc.PeerConnectionFailureReason
import com.ditchoom.webrtc.PeerConnectionState
import com.ditchoom.webrtc.RtcPeerConnection
import com.ditchoom.webrtc.SelectedPath
import com.ditchoom.webrtc.WebRtcException
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.CandidatePair
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.datachannel.Connection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConnection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The published consumer harness: drive a full two-peer WebRTC establishment (ICE, DTLS, SCTP and a data channel) over a virtual
 * UDP network, on the virtual clock of `runTest`, with a typed scenario DSL. Everything replays at zero wall-clock on every
 * platform the module builds, with no docker and no OS sockets:
 *
 * ```kotlin
 * runTest {
 *     withWebRtcHarness(scope = backgroundScope) {
 *         natType(NatType.Symmetric)      // both peers behind a symmetric NAT (RFC 4787)
 *         relayOnly()                     // offer only relayed candidates
 *         impaired(loss = 0.05)           // 5% of the datagrams lost, at numbers the schedule places
 *         val echoed = roundTrip("ping")  // establish, open a data channel, echo a message
 *         assertEquals("ping", echoed)
 *     }
 * }
 * ```
 *
 * **Seams are injected**: [scope] owns every coroutine and must belong to a `runTest` (the harness reads its scheduler's clock, so
 * a session waits on the same virtual time the test does); [bufferFactory] backs every allocation of the two sessions through a
 * pooled tracker, so the scenario can answer for its buffers as well as count them ([WebRtcHarnessScope.allocationCount],
 * [WebRtcHarnessScope.assertNoBufferLeaks], [BufferCensus]). Entropy is the platform's, as in production; a scenario's
 * losses are placed by a schedule and never drawn, so the same scenario gives the same trace on every run.
 *
 * **Typed errors, never stringly**: an establishment that fails surfaces as a [WebRtcException] carrying the sealed
 * [PeerConnectionFailureReason], exactly as the production `NativePeerConnection` reports it; a scenario that never converges trips
 * the virtual `withTimeout([establishTimeout])` watchdog (observable state plus a watchdog, never a wall-clock budget).
 *
 * @param establishTimeout the virtual-time watchdog for reaching `Connected`/`Failed` on both peers.
 */
public suspend fun withWebRtcHarness(
    scope: CoroutineScope,
    bufferFactory: BufferFactory = BufferFactory.Default,
    establishTimeout: Duration = 60.seconds,
    block: suspend WebRtcHarnessScope.() -> Unit,
) {
    (webRtcHarnessSupport() as? HarnessSupport.Unavailable)?.let { throw WebRtcHarnessUnavailableException(it.reason) }
    val harnessScope =
        WebRtcHarnessScope(
            scope = scope,
            bufferFactory = bufferFactory,
            establishTimeout = establishTimeout,
        )
    try {
        harnessScope.block()
    } catch (t: Throwable) {
        // The scenario's own failure is the one worth reporting; a teardown that also fails on the way
        // out must not replace it.
        runCatching { harnessScope.close() }
        throw t
    }
    harnessScope.close()
}

/**
 * The scoped DSL of a [withWebRtcHarness] scenario. Configuration setters ([natType], [relayOnly],
 * [impaired]) describe the topology and must precede [establish]/[roundTrip]; calling one after the
 * peers are up is a misuse and throws. The lifecycle is modeled as a value (`connection == null` means
 * "still configuring"), so an illegal "reconfigure a live scenario" is a single guarded check, not a
 * scatter of booleans.
 */
public class WebRtcHarnessScope internal constructor(
    private val scope: CoroutineScope,
    private val bufferFactory: BufferFactory,
    private val establishTimeout: Duration,
) {
    private val counting = TrackingBufferFactory(bufferFactory)

    // Everything the harness itself launches — the two signaling forwarders, the echo responder, and the
    // vnet's STUN/TURN servers — runs here rather than directly on the caller's [scope], so [close] can
    // stop exactly the harness's coroutines and JOIN them. Joining is the load-bearing half: a cancelled
    // coroutine's `finally` is where the last in-flight buffers go back, and a census taken before those
    // have run reports a leak the scenario does not have.
    private val harnessJob = SupervisorJob(scope.coroutineContext[Job])
    private val harnessScope = CoroutineScope(scope.coroutineContext + harnessJob)

    private var natType: NatType = NatType.None
    private var relayOnly: Boolean = false
    private var impairment: NetworkImpairment? = null
    private var connection: WebRtcHarnessConnection? = null
    private var network: VirtualIceNetwork? = null
    private var closed = false

    /** Buffers allocated by the vnet + both peers' ICE/SCTP so far — the no-runaway-allocation invariant. */
    public val allocationCount: Long get() = counting.allocationCount

    /** Place **both** peers behind [type] (RFC 4787). Default [NatType.None] (flat, direct). */
    public fun natType(type: NatType) {
        checkConfigurable()
        natType = type
    }

    /** Constrain ICE to TURN-relay candidates only — no host/srflx offered (forces the relay path). */
    public fun relayOnly() {
        checkConfigurable()
        relayOnly = true
    }

    /** Apply a [NetworkImpairment] to the link. */
    public fun impaired(impairment: NetworkImpairment) {
        checkConfigurable()
        this.impairment = impairment
    }

    /** Apply base [delay] ± [jitter], [loss], and [duplicate] to the link (netem analogue). */
    public fun impaired(
        loss: Double = 0.0,
        delay: Duration = Duration.ZERO,
        jitter: Duration = Duration.ZERO,
        duplicate: Double = 0.0,
    ) {
        impaired(NetworkImpairment.of(delay = delay, jitter = jitter, loss = loss, duplicate = duplicate))
    }

    /**
     * Stand up the configured topology, wire two [NativePeerConnection]s over the vnet, drive scripted
     * offer/answer + trickle, and suspend (under the [establishTimeout] virtual watchdog) until **both**
     * peers reach `Connected`. Idempotent — repeated calls return the same live [WebRtcHarnessConnection].
     *
     * @throws WebRtcException if either peer reaches `Failed` (carrying the typed reason).
     */
    public suspend fun establish(): WebRtcHarnessConnection {
        check(!closed) { "the harness scenario is closed" }
        connection?.let { return it }

        val scheduler =
            checkNotNull(scope.coroutineContext[TestCoroutineScheduler]) {
                "the harness runs on the virtual clock of runTest: pass its backgroundScope"
            }
        // The network and the two servers are the scenery: their memory comes from the caller's factory and is not counted.
        // Everything the two sessions allocate comes from [counting].
        val net = VirtualIceNetwork(bufferFactory) { scheduler.currentTime * NANOS_PER_MILLI }.also { network = it }
        net.serve(harnessScope, StunServerMachine(), bufferFactory, STUN_END)
        net.serve(
            harnessScope,
            TurnServerMachine(
                TURN_END.toPeerKey(),
                RELAY_ENDS.map { it.toPeerKey() },
                bufferFactory,
                mapOf(TURN_USERNAME to TURN_PASSWORD),
            ),
            bufferFactory,
            TURN_END,
            *RELAY_ENDS.toTypedArray(),
        )
        val profile = natType.toProfileOrNull()
        val aliceHost = if (profile == null) FLAT_ALICE else NAT_ALICE
        val bobHost = if (profile == null) FLAT_BOB else NAT_BOB
        val aliceNetwork = peerNetwork(net, profile?.let { NatSite(net, NAT_ALICE_PUBLIC, it, bufferFactory) })
        val bobNetwork = peerNetwork(net, profile?.let { NatSite(net, NAT_BOB_PUBLIC, it, bufferFactory) })
        val config =
            PeerConnectionConfig.Default.withIce(IceConfig(bufferFactory = counting)).withSctp(SctpConfig(bufferFactory = counting))

        val offerer =
            NativePeerConnection(
                scope = harnessScope,
                network = aliceNetwork,
                gathering = gatheringPolicy(aliceHost, natted = profile != null),
                config = config,
            )
        val answerer =
            NativePeerConnection(
                scope = harnessScope,
                network = bobNetwork,
                gathering = gatheringPolicy(bobHost, natted = profile != null),
                config = config,
            )

        // Signaling seam: each peer's trickled candidates reach the other. The scenario gets a copy to look at.
        val alice = ScenarioPeer(offerer)
        val bob = ScenarioPeer(answerer)
        harnessScope.launch { alice.trickleTo(answerer) }
        harnessScope.launch { bob.trickleTo(offerer) }
        harnessScope.launch { alice.handOutChannels() }
        // The echo behind [roundTrip] answers on its own channels only: every other one the scenario opens is the scenario's.
        harnessScope.launch { bob.handOutChannels { echo -> harnessScope.launch { echoOn(echo) } } }

        answerer.setRemoteDescription(offerer.setLocalDescription())
        offerer.setRemoteDescription(answerer.setLocalDescription())

        val selectedPair =
            withTimeout(establishTimeout) {
                val pair = offerer.awaitConnected()
                answerer.awaitConnected()
                pair
            }

        val manifest =
            HarnessManifest(
                natType = natType,
                relayOnly = relayOnly,
                impairment = impairment,
                offerer = aliceHost.toEndpoint(),
                answerer = bobHost.toEndpoint(),
                stun = STUN_END.toEndpoint(),
                turn = TURN_END.toEndpoint(),
            )
        return WebRtcHarnessConnection(manifest, selectedPair, alice, bob).also { connection = it }
    }

    /**
     * [establish] (if not already), open a DataChannel labeled [label] from the offerer, send [message],
     * and return the answerer's echo of it. The whole ICE+DTLS+SCTP+DCEP path is exercised per call.
     */
    public suspend fun roundTrip(
        message: String,
        label: String = "harness",
    ): String {
        val conn = establish()
        return withTimeout(establishTimeout) {
            val channel = conn.offerer.createDataChannel(DataChannelConfig(label = label, protocol = ECHO_PROTOCOL))
            // Sent as TEXT: this helper's contract is "send a string, get the string back", and text is
            // what a browser peer sends for that. A Text owns no buffer, so only the echo is ours to
            // release — it arrives as a transfer the collector owes (see the responder in [establish]).
            //
            // This does NOT weaken the buffer census, and the reason is worth stating because the obvious
            // guess is wrong: the census counts chunks the POOL created across the whole relay path — every
            // vnet delivery copy, both peers' ICE/DTLS/SCTP, the TURN control and relay loops — not the
            // message payload. A Text send still allocates one, inside the stack, through the stack's own
            // injected factory. `assertNoBufferLeaks` fails outright on `chunksCreated == 0`, so a census
            // that stopped exercising anything reports that rather than passing.
            channel.send(DataChannelPayload.Text(message))
            val echoed = channel.receive().first()
            try {
                when (echoed) {
                    is DataChannelPayload.Text -> echoed.text.toString()
                    is DataChannelPayload.Binary -> echoed.bytes.decodeUtf8()
                }
            } finally {
                echoed.release()
            }
        }
    }

    /**
     * Tear the scenario down: close both peers (graceful SCTP shutdown included), stop and **join** every
     * coroutine the harness launched, then unbind the vnet. Idempotent, and called for you when a
     * [withWebRtcHarness] block ends — so a consumer only calls it to measure earlier than that.
     *
     * Joining rather than merely cancelling is what makes [bufferCensus] answerable: the last buffers of a
     * torn-down session go back in a cancelled coroutine's `finally`, and a census taken before those have
     * been dispatched reports a leak that is not there.
     */
    public suspend fun close() {
        if (closed) return
        closed = true
        connection?.let { live ->
            live.offerer.close()
            live.answerer.close()
        }
        harnessJob.cancelAndJoin()
        // Last: whatever is still in flight was never delivered. Closing after the peers are gone is what makes that true.
        network?.net?.close()
    }

    /**
     * [close] the scenario and report what it did with its buffers — the standing no-leak invariant as a
     * value. See [BufferCensus] for why `outstandingChunks` is the claim that matters and
     * `unreleasedBuffers` is the one that names *which*.
     */
    public suspend fun bufferCensus(): BufferCensus {
        close()
        return counting.census()
    }

    /**
     * [close] the scenario and fail unless **every buffer it allocated came back** — directive #6's
     * invariant, which until now only this library's own fixtures could assert.
     *
     * [what] names the scenario in the failure, since a count alone says nothing about where. Throws
     * [AssertionError], so it reads like any other assertion in a `kotlin.test` body without this
     * published artifact having to depend on a test framework.
     */
    public suspend fun assertNoBufferLeaks(what: String = "the harness scenario") {
        val census = bufferCensus()
        if (census.unreleasedBuffers != 0) {
            throw AssertionError(
                "$what leaked ${census.unreleasedBuffers} of ${census.allocations} buffer(s): " +
                    "they were never released back to the pool — $census",
            )
        }
        // Not folded into isDrained's message: a saturated pool is a broken MEASUREMENT, not a leak, and
        // saying so is the difference between fixing a fixture and hunting a bug that is not there.
        if (census.saturated) {
            throw AssertionError(
                "$what filled the harness buffer pool (peak ${census.peakPoolSize} of ${census.poolCapacity}) — " +
                    "a full pool drops returned chunks, so this measurement cannot be trusted — $census",
            )
        }
        if (census.outstandingChunks != 0) {
            throw AssertionError(
                "$what did not return every chunk: the pool created ${census.chunksCreated} and only " +
                    "${census.chunksIdle} are idle, so ${census.outstandingChunks} still has a reference nobody " +
                    "released (a slice, not a missing free) — $census",
            )
        }
        if (census.chunksCreated == 0) {
            throw AssertionError("$what never allocated a chunk — it cannot have exercised anything — $census")
        }
    }

    // Host, server-reflexive (when a NAT is in the way) and relay normally; relayed candidates only when forced.
    private fun gatheringPolicy(
        host: TransportAddress,
        natted: Boolean,
    ): IceGatheringPolicy =
        IceGatheringPolicy {
            GatherPlan(
                hosts = listOf(host),
                stunServers = if (natted) listOf(STUN_END) else emptyList(),
                turnServers = listOf(TurnServer(TURN_END, TURN_USERNAME, TURN_PASSWORD)),
                offer = if (relayOnly) CandidateOffer.RelayedOnly else CandidateOffer.All,
            )
        }

    private fun peerNetwork(
        net: IceNetwork,
        site: NatSite?,
    ): IceNetwork {
        val routed = site ?: net
        val placed = impairment ?: return routed
        return ImpairedIceNetwork(routed, bufferFactory, placed.toPlaced())
    }

    private fun checkConfigurable() =
        check(connection == null) { "the harness is already established; configure natType/relayOnly/impaired before establish()" }

    /**
     * An inbound message is TRANSFERRED to its collector, so this responder owes it a release once it has been echoed: `send` reads the
     * message and never takes it. Skipping that would leak one reassembly buffer per echoed message, in the harness rather than in the
     * stack, which is precisely the kind of accounting [BufferCensus] must not invent.
     */
    private suspend fun echoOn(channel: Connection<DataChannelPayload>) =
        channel.receive().collect { message ->
            try {
                // Echoed whole: a Text round-trips as Text, so a harness user asserting the message KIND survives the wire gets a
                // truthful answer.
                channel.send(message)
            } finally {
                message.release()
            }
        }

    private suspend fun RtcPeerConnection.awaitConnected(): CandidatePair? {
        val state =
            connectionState.first {
                when (it) {
                    is PeerConnectionState.Connected -> true
                    is PeerConnectionState.Failed -> throw WebRtcException(it.reason)
                    else -> false
                }
            }
        // The harness surfaces a plain pair-or-null: a scenario asserts on the pair it got, and "the browser
        // owns selection internally" is not a case a harness scenario can do anything with.
        return when (val path = (state as PeerConnectionState.Connected).path) {
            SelectedPath.Opaque -> null
            is SelectedPath.Known -> path.pair
        }
    }

    private fun TransportAddress.toEndpoint(): HarnessEndpoint = HarnessEndpoint(ip.toString(), port.toInt())
}

/** One of the two peers as the scenario sees it. The kit does its signalling, and takes nothing out of its channels by that. */
@OptIn(ExternalRtcPeerConnectionImplementation::class)
private class ScenarioPeer(
    private val session: NativePeerConnection,
) : RtcPeerConnection by session {
    private val candidates = Channel<IceTrickle>(Channel.UNLIMITED)
    override val localIceCandidates: ReceiveChannel<IceTrickle> get() = candidates

    private val channels = Channel<Connection<DataChannelPayload>>(Channel.UNLIMITED)
    override val incomingDataChannels: ReceiveChannel<Connection<DataChannelPayload>> get() = channels

    suspend fun trickleTo(peer: RtcPeerConnection) {
        for (candidate in session.localIceCandidates) {
            candidates.trySend(candidate)
            peer.addIceCandidate(candidate)
        }
        candidates.close()
    }

    suspend fun handOutChannels(echo: (Connection<DataChannelPayload>) -> Unit = { channels.trySend(it) }) {
        for (channel in session.incomingDataChannels) {
            if ((channel as? DataChannelConnection)?.config?.protocol == ECHO_PROTOCOL) echo(channel) else channels.trySend(channel)
        }
        channels.close()
    }
}

/** The `protocol` of the channels [WebRtcHarnessScope.roundTrip] opens. */
private const val ECHO_PROTOCOL = "webrtc-testsuite.echo"

private const val NANOS_PER_MILLI = 1_000_000L
private const val TURN_USERNAME = "ice"
private const val TURN_PASSWORD = "s3cret"

private fun v4(
    a: Int,
    b: Int,
    c: Int,
    d: Int,
): IpAddress = IpAddress.V4(((a shl 24) or (b shl 16) or (c shl 8) or d).toUInt())

// The public segment is 203.0.113.0/24 (TEST-NET-3): the servers, the NATs' external addresses, and in the flat topology the hosts
// too. Each private segment is a distinct 10.x.y.0/24.
private val STUN_END = TransportAddress(v4(203, 0, 113, 2), 3478u)
private val TURN_END = TransportAddress(v4(203, 0, 113, 9), 3478u)
private val RELAY_ENDS = (0 until 4).map { TransportAddress(v4(203, 0, 113, 9), (50_000 + it).toUShort()) }
private val FLAT_ALICE = TransportAddress(v4(203, 0, 113, 31), 5000u)
private val FLAT_BOB = TransportAddress(v4(203, 0, 113, 32), 5000u)
private val NAT_ALICE = TransportAddress(v4(10, 0, 0, 2), 5000u)
private val NAT_BOB = TransportAddress(v4(10, 0, 1, 2), 5000u)
private val NAT_ALICE_PUBLIC = v4(203, 0, 113, 10)
private val NAT_BOB_PUBLIC = v4(203, 0, 113, 20)

/**
 * A live, established two-peer harness scenario: the resolved [manifest], the ICE [selectedPair] (as the
 * offerer sees it — inspect `selectedPair.local.type` to assert `Relayed` under [WebRtcHarnessScope.relayOnly]),
 * and the two [RtcPeerConnection]s for direct data-channel exercise.
 */
public class WebRtcHarnessConnection internal constructor(
    public val manifest: HarnessManifest,
    public val selectedPair: CandidatePair?,
    public val offerer: RtcPeerConnection,
    public val answerer: RtcPeerConnection,
)

/**
 * Decode a whole [ReadBuffer]'s remaining bytes as UTF-8, buffer-native (no array copy).
 *
 * Lenient: ill-formed bytes substitute U+FFFD rather than throwing, so a scenario that corrupts a payload
 * fails on the assertion that names the expected text instead of on an exception raised inside the decode.
 */
private fun ReadBuffer.decodeUtf8(): String = readText(remaining())
