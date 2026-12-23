package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.CheckLimit
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.Jitter
import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A test of whole sessions. However [body] left them, each is closed after it, and then nothing of any may be left: no memory of any layer, no
 * coroutine and so no timer, no end on a network. Its sessions come from [session] and its networks from [testNet], which write them down here.
 */
internal fun sessionTest(
    timeout: Duration = 60.seconds,
    body: suspend TestScope.() -> Unit,
): TestResult {
    val held = Held()
    return runTest(held, timeout) {
        body()
        held.nothingStays(this)
    }
}

/** A session whose memory and coroutines are counted, unless the test gives it a memory of its own in one of the configs. */
internal fun session(
    scope: CoroutineScope,
    network: IceNetwork,
    gathering: IceGatheringPolicy,
    dtls: PureKotlinDtls = PureKotlinDtls(),
    config: PeerConnectionConfig = PeerConnectionConfig.Default,
    limit: CheckLimit = CheckLimit(),
    jitter: Jitter = Jitter.fresh(),
): NativePeerConnection {
    val held = scope.coroutineContext.held
    val life = held.life(scope)
    val pc =
        NativePeerConnection(
            scope + life,
            network,
            gathering,
            if (dtls.config.bufferFactory.isUncounted()) dtls.with(held.memory("DTLS")) else dtls,
            config
                .withIce(if (config.iceConfig.bufferFactory.isUncounted()) config.iceConfig.with(held.memory("ICE")) else config.iceConfig)
                .withSctp(
                    if (config.sctpConfig.bufferFactory.isUncounted()) config.sctpConfig.with(held.memory("SCTP")) else config.sctpConfig,
                ),
            limit,
            jitter,
        )
    held.toClose += pc::close
    return pc
}

/** [webRtcOver] whose memory and coroutines are counted. */
internal fun webRtcIn(
    network: IceNetwork,
    scope: CoroutineScope,
    gathering: OwnStackGathering,
    configure: WebRtcConfig.Builder.() -> Unit = {},
): WebRtc {
    val held = scope.coroutineContext.held
    val webRtc =
        webRtcOver(network, scope + held.life(scope), gathering) {
            ownStack { bufferFactory = held.memory("whole") }
            configure()
        }
    held.toClose += webRtc::close
    return webRtc
}

/** For what a test itself puts beside its sessions: it ends after they are closed, and is counted like them. */
internal fun CoroutineScope.untilTheEnd(): CoroutineScope {
    val held = coroutineContext.held
    val life = held.life(this)
    held.besides += life
    return this + life
}

/** What this test's sessions hold. */
internal val CoroutineContext.held: Held get() = checkNotNull(this[Held]) { "a test of sessions is a sessionTest" }

internal class Held : AbstractCoroutineContextElement(Held) {
    companion object : CoroutineContext.Key<Held>

    val toClose = ArrayList<suspend () -> Unit>()
    val besides = ArrayList<Job>()
    private val networks = ArrayList<VirtualIceNetwork>()
    private val lives = ArrayList<Job>()
    private val memories = ArrayList<Pair<String, LeakTrackingFactory>>()

    fun network(net: VirtualIceNetwork) {
        networks += net
    }

    /** The parent of one session's coroutines. */
    fun life(scope: CoroutineScope): CompletableJob = SupervisorJob(scope.coroutineContext[Job]).also { lives += it }

    fun memory(of: String): BufferFactory = LeakTrackingFactory().also { memories += "$of memory of session ${lives.size}" to it }

    /**
     * When the closes return, all memory is back. A coroutine they have cancelled, and an end that one closes, may need one more turn of its thread:
     * that is granted here, and no time.
     */
    suspend fun nothingStays(test: TestScope) {
        for (close in toClose) close()
        assertEquals(emptyList(), memoryLeft(), "left when the closes had returned")
        for (beside in besides) beside.cancel()
        test.testScheduler.runCurrent()
        assertEquals(emptyList(), left(), "left after every session was closed")
        for ((_, memory) in memories) memory.free()
    }

    private fun memoryLeft(): List<String> =
        memories
            .filter { (_, memory) -> memory.outstandingChunks != 0 }
            .map { (what, memory) -> "${memory.outstandingChunks} pieces of the $what" }

    fun left(): List<String> =
        memoryLeft() +
            lives.withIndex().flatMap { (i, life) -> life.children.map { "a coroutine of session ${i + 1}: $it" } } +
            networks.flatMap { net -> net.sessionEnds.map { "the end $it" } }
}

/** Memory that nobody counts: what the configs of the three layers have unless a test says otherwise. Each layer has a default of its own. */
private val uncounted = listOf(IceConfig().bufferFactory, DtlsConfig().bufferFactory, SctpConfig().bufferFactory, BufferFactory.Default)

private fun BufferFactory.isUncounted() = uncounted.any { it === this }

private fun PureKotlinDtls.with(memory: BufferFactory) =
    PureKotlinDtls(
        DtlsConfig(memory, config.enableDtls13, config.keyExchangeGroup, config.maxDatagramSize, config.handshakeTimeout, config.random),
    )

private fun IceConfig.with(memory: BufferFactory) =
    IceConfig(
        ta = ta,
        checkPolicy = checkPolicy,
        consentInterval = consentInterval,
        consentTimeout = consentTimeout,
        establishmentTimeout = establishmentTimeout,
        bufferFactory = memory,
    )

private fun SctpConfig.with(memory: BufferFactory) =
    SctpConfig(
        rtoInitial = rtoInitial,
        rtoMin = rtoMin,
        rtoMax = rtoMax,
        maxInitRetransmits = maxInitRetransmits,
        maxAssociationRetransmits = maxAssociationRetransmits,
        maxPayloadBytes = maxPayloadBytes,
        receiveWindowBytes = receiveWindowBytes,
        initialCwndMtus = initialCwndMtus,
        sackDelay = sackDelay,
        outboundStreams = outboundStreams,
        inboundStreams = inboundStreams,
        maxShutdownRetransmits = maxShutdownRetransmits,
        sendBufferHighWaterBytes = sendBufferHighWaterBytes,
        sendBufferLowWaterBytes = sendBufferLowWaterBytes,
        bufferFactory = memory,
        receiveOverrun = receiveOverrun,
        receiveMessageLimit = receiveMessageLimit,
        streamGrowth = streamGrowth,
        zeroChecksum = zeroChecksum,
        pathMtu = pathMtu,
    )
