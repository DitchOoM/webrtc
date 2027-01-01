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

/** A session whose memory and coroutines are counted. A memory of the test's own in one of the configs is counted as well ([Held.counted]). */
internal fun session(
    scope: CoroutineScope,
    network: IceNetwork,
    gathering: IceGatheringPolicy,
    dtls: PureKotlinDtls = PureKotlinDtls(),
    config: PeerConnectionConfig = PeerConnectionConfig.Default,
    limit: CheckLimit = CheckLimit(),
    jitter: Jitter = Jitter.fresh(),
    watched: () -> WatchedNetwork = { WatchedNetwork.None },
): NativePeerConnection {
    val held = scope.coroutineContext.held
    val life = held.life(scope)
    val pc =
        NativePeerConnection(
            scope + life,
            network,
            gathering,
            dtls.with(held.counted(dtls.config.bufferFactory, "DTLS")),
            config
                .withIce(config.iceConfig.with(held.counted(config.iceConfig.bufferFactory, "ICE")))
                .withSctp(config.sctpConfig.with(held.counted(config.sctpConfig.bufferFactory, "SCTP"))),
            limit,
            jitter,
            watched,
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
    held.counted(webRtc.config.ownStack.bufferFactory, "whole")
    held.toClose += webRtc::close
    return webRtc
}

/** A session of the browser's kind, whose coroutines are counted. Its memory is what the test's [peer] brings, for [Held.counted]. */
internal fun browserSession(
    scope: CoroutineScope,
    peer: BrowserPeer,
): BrowserPeerConnection {
    val held = scope.coroutineContext.held
    val life = held.life(scope)
    val pc = BrowserPeerConnection(scope + life, peer, WebRtcConfig.LOST_PATH_PATIENCE)
    life.complete() // when the session has: it leaves its scope free
    held.toClose += pc::close
    return pc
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

    /** The pace of the talk of the newest world of a test that has worlds one after the other ([RoamWorld]): the one before it stops talking. */
    var worldsTalk: kotlinx.coroutines.flow.MutableStateFlow<Long>? = null
    val besides = ArrayList<Job>()
    private val networks = ArrayList<VirtualIceNetwork>()
    private val lives = ArrayList<Job>()
    private val memories = ArrayList<Pair<String, LeakTrackingFactory>>()
    private val uncountable = ArrayList<BufferFactory>()

    fun network(net: VirtualIceNetwork) {
        networks += net
    }

    /** How many there were, which is the number of the last one. */
    val sessions: Int get() = lives.size

    /** The parent of one session's coroutines. */
    fun life(scope: CoroutineScope): CompletableJob = SupervisorJob(scope.coroutineContext[Job]).also { lives += it }

    fun memory(of: String): BufferFactory = LeakTrackingFactory().also { count(it, of) }

    /** The memory a session gets where a test gives it [own]: that one, now counted, or a counted one in place of a default. */
    fun counted(
        own: BufferFactory,
        of: String,
    ): BufferFactory =
        when {
            own is LeakTrackingFactory -> own.also { count(own, of) }
            own.isUncounted() -> memory(of)
            else -> own.also { check(uncountable.any { it === own }) { "nobody counts the $of memory of session ${lives.size}" } }
        }

    /** A memory that is not to come back, because the test is about that. */
    fun <F : BufferFactory> neverBack(memory: F): F = memory.also { uncountable += it }

    private fun count(
        memory: LeakTrackingFactory,
        of: String,
    ) {
        if (memories.none { it.second === memory }) memories += "$of memory of session ${lives.size}" to memory
    }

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
