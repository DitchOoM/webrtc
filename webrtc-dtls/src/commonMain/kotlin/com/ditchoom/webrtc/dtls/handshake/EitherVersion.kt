@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.ServerHello
import com.ditchoom.webrtc.dtls.wire.Tls13Bodies
import com.ditchoom.webrtc.dtls.wire.releaseDecodedViews
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * A client whose hello offers DTLS 1.3 and 1.2. The server chooses with its first message, which is in clear text, so anybody can have sent it.
 * The first answer in DTLS 1.2 therefore puts a DTLS 1.2 handshake beside the one in 1.3, and the one whose peer proves itself is the one. There
 * are never more than these two, and what the second does is taken from the same [Trials].
 */
internal class EitherVersion(
    private val dtls13: Dtls13Handshake,
    private val continueIn12: (Beginning.HelloForBoth) -> Dtls12Handshake,
) : DtlsHandshakeFsm {
    private sealed interface Going {
        data object Only13 : Going

        class Both(
            val dtls12: Dtls12Handshake,
        ) : Going

        class Settled(
            val on: DtlsHandshakeFsm,
        ) : Going
    }

    private var going: Going = Going.Only13
    private var roundTrip: Duration = Duration.INFINITE

    private val all: List<DtlsHandshakeFsm>
        get() =
            when (val g = going) {
                Going.Only13 -> listOf(dtls13)
                is Going.Both -> listOf(dtls13, g.dtls12)
                is Going.Settled -> listOf(g.on)
            }

    /** Those with something to repeat. The first hello is one for both, so one of them repeats it. */
    private val repeating: List<DtlsHandshakeFsm>
        get() = all.filter { fsm -> going !is Going.Both || fsm !is Dtls12Handshake || fsm.hasSpoken }

    override fun start(now: Instant): DtlsStep = dtls13.start(now)

    override fun onDatagram(
        datagram: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        val hello = dtls13.hello
        if (going == Going.Only13 && hello is OurHello.Sent && isAnswerIn12(datagram)) {
            val dtls12 = continueIn12(Beginning.HelloForBoth(hello.body))
            if (roundTrip.isFinite()) dtls12.pathMeasured(roundTrip)
            dtls12.start(now)
            going = Going.Both(dtls12)
        }
        return each(all) { it.onDatagram(datagram, now) }
    }

    /** One that has ended leaves the handshake to the other; the first that is sure of its peer ends the other. */
    private inline fun each(
        fsms: List<DtlsHandshakeFsm>,
        step: (DtlsHandshakeFsm) -> DtlsStep,
    ): DtlsStep {
        val records = ArrayList<ReadBuffer>()
        for (fsm in fsms) {
            val done = step(fsm)
            records += done.records
            val others = all - fsm
            when (fsm.standing) {
                is DtlsHandshakeFsm.Standing.Unproven -> if (others.isEmpty()) return DtlsStep(records, done.applicationData, done.state)
                DtlsHandshakeFsm.Standing.Proven -> {
                    others.forEach { it.close() }
                    going = Going.Settled(fsm)
                    return DtlsStep(records, done.applicationData, done.state)
                }
                DtlsHandshakeFsm.Standing.Over -> {
                    // Both have refused it for the same reason, and no version is left (RFC 8446 section 4.1.3).
                    val isDowngrade = (done.state as? DtlsState.Failed)?.reason == DtlsFailureReason.DowngradeDetected
                    if (others.isEmpty() || isDowngrade) {
                        others.forEach { it.close() }
                        going = Going.Settled(fsm)
                        return DtlsStep(records, done.applicationData, done.state)
                    }
                    fsm.close()
                    going = Going.Settled(others.single())
                }
            }
        }
        return DtlsStep(records, emptyList(), DtlsState.Handshaking)
    }

    /** Whether there is a message in [datagram] that only a DTLS 1.2 server sends first. */
    private fun isAnswerIn12(datagram: ReadBuffer): Boolean {
        val records = DtlsRecord.decodeAll(datagram) ?: return false
        try {
            return records.any { it.contentType == ContentType.Handshake && it.epoch == 0 && isAnswerIn12(it) }
        } finally {
            records.releaseDecodedViews()
        }
    }

    private fun isAnswerIn12(record: DtlsRecord): Boolean {
        val fragments = HandshakeFragment.decodeAll(record.fragment) ?: return false
        try {
            return fragments.any {
                it.msgType == HandshakeType.HelloVerifyRequest || (it.msgType == HandshakeType.ServerHello && !choosesDtls13(it))
            }
        } finally {
            fragments.releaseDecodedViews()
        }
    }

    /** A part of a hello does not say; the DTLS 1.2 handshake then waits beside the other for the rest. */
    private fun choosesDtls13(fragment: HandshakeFragment): Boolean {
        if (fragment.fragmentLength != fragment.length) return false
        val hello = ServerHello.parse(fragment.fragmentBody) ?: return true // nobody's
        return try {
            hello.extensions.any {
                it.type == ExtensionType.SupportedVersions && Tls13Bodies.selectedVersion(it.body) == ProtocolVersion.Dtls13.value
            }
        } finally {
            hello.releaseViews()
        }
    }

    override fun onTimeout(now: Instant): DtlsStep =
        each(repeating.filter { fsm -> fsm.nextDeadline(now)?.let { it <= now } == true }) { it.onTimeout(now) }

    override fun nextDeadline(now: Instant): Instant? = repeating.mapNotNull { it.nextDeadline(now) }.minOrNull()

    override fun sealApplicationData(
        applicationData: ReadBuffer,
        now: Instant,
    ): DtlsStep = proven()?.sealApplicationData(applicationData, now) ?: NOTHING

    private fun proven(): DtlsHandshakeFsm? = all.singleOrNull { it.standing == DtlsHandshakeFsm.Standing.Proven }

    override fun beginClose(now: Instant): DtlsStep {
        val steps = all.map { it.beginClose(now) }
        return DtlsStep(steps.flatMap { it.records }, emptyList(), DtlsState.Closed)
    }

    override fun exportKeyingMaterial(
        label: String,
        context: ReadBuffer?,
        length: Int,
    ): ReadBuffer? = proven()?.exportKeyingMaterial(label, context, length)

    override val hasOpenedKeys: Boolean get() = all.any { it.hasOpenedKeys }

    /** Of two, the one in DTLS 1.2 was begun because the peer spoke it, so it knows better why there is no handshake. */
    override val standing: DtlsHandshakeFsm.Standing get() = all.last().standing

    override fun pathMeasured(roundTrip: Duration) {
        this.roundTrip = roundTrip
        for (fsm in all) fsm.pathMeasured(roundTrip)
    }

    override fun close() {
        for (fsm in all) fsm.close()
    }

    private companion object {
        val NOTHING = DtlsStep(emptyList(), emptyList(), DtlsState.Handshaking)
    }
}

/** The first hello of a client, which it may have to say again. */
internal sealed interface OurHello {
    data object NotSent : OurHello

    /** [body] is its message without the header, and the handshake's to free. */
    class Sent(
        val body: ReadBuffer,
    ) : OurHello
}
