@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.sctp.InternalSctpApi
import com.ditchoom.webrtc.sctp.association.DeliveryReceipt
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathIdentity
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpAssociation
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpEvent
import com.ditchoom.webrtc.sctp.association.SctpOutput
import com.ditchoom.webrtc.sctp.association.SctpPacketLimit
import com.ditchoom.webrtc.sctp.association.SctpPathProfile
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import com.ditchoom.webrtc.sctp.datachannel.AssociationEnd
import com.ditchoom.webrtc.sctp.datachannel.endedBy
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * An SCTP association as a socket [DatagramMachine]: every datagram is one SCTP packet from [peer], and what the association
 * transmits leaves as datagrams to [peer]. It rides any datagram path, the link itself or a DTLS machine's decrypted side.
 *
 * Commands ([associate], [send], [shutdown]) and the association's outputs ([drain]) are the application's side and are
 * called between turns of the host, never from inside one: a command is recorded and applied at the next flush, which is
 * where output is written. The machine reads the path's epoch each flush; when it changes, the association is told its path
 * moved (RFC 8261 section 6.1) with an identity of its own count, so PMTU probing and the retransmission budget start again.
 */
@InternalSctpApi
public class SctpMachine(
    private val association: SctpAssociation,
    private val local: PeerKey,
    private val peer: PeerKey,
    private val pathOverhead: PathOverheadBytes,
) : DatagramMachine {
    private val commands = ArrayDeque<SctpEvent>()
    private val transmits = ArrayDeque<SctpOutput.Transmit>()
    private val outputs = ArrayDeque<SctpOutput>()
    private var seenEpoch: PathEpoch? = null
    private var pathCount = 0u

    private sealed interface Life {
        data object Running : Life

        class Over(
            val end: AssociationEnd,
        ) : Life
    }

    private var life: Life = Life.Running

    /** The state its outputs have told of so far: when it says that it failed, the one it failed in. */
    private var told: SctpAssociationState = association.state

    /** How the association ended, the first end it had, or [running] while it has not. */
    public fun <T> ending(
        running: T,
        over: (AssociationEnd) -> T,
    ): T =
        when (val l = life) {
            Life.Running -> running
            is Life.Over -> over(l.end)
        }

    /** The association, for its state. Drive it only through this machine. */
    public val state: com.ditchoom.webrtc.sctp.association.SctpAssociationState get() = association.state

    /** How many paths the association has been told about: 1 after the first flush, one more per epoch change below. */
    public val pathsSeen: Int get() = pathCount.toInt()

    /** Begin the four-way handshake at the next flush. */
    public fun associate() {
        commands.addLast(SctpEvent.Associate)
    }

    /** Send one message at the next flush. The payload is read then. */
    public fun send(
        options: SctpSendOptions,
        payload: ReadBuffer,
    ) {
        commands.addLast(SctpEvent.SendMessage(options, payload))
    }

    /** Credit a delivered message back to the receive window, at the next flush ([SctpEvent.MessageConsumed]). */
    public fun consumed(receipt: DeliveryReceipt) {
        commands.addLast(SctpEvent.MessageConsumed(receipt))
    }

    /** Ask for an orderly shutdown at the next flush. */
    public fun shutdown() {
        commands.addLast(SctpEvent.Shutdown)
    }

    /** Hands every output the association produced since the last call (messages, state changes, aborts) to [sink], oldest first. */
    public fun drain(sink: (SctpOutput) -> Unit) {
        while (outputs.isNotEmpty()) sink(outputs.removeFirst())
    }

    private fun apply(list: List<SctpOutput>) {
        for (o in list) {
            when (o) {
                is SctpOutput.Transmit -> transmits.addLast(o)
                is SctpOutput.ReclaimRetained -> o.packet.freeIfNeeded()
                is SctpOutput.Aborted -> {
                    end(told.endedBy(AssociationEnd.Failed(o.reason)))
                    outputs.addLast(o)
                }
                is SctpOutput.StateChanged -> {
                    told = o.state
                    if (o.state == SctpAssociationState.Closed) end(AssociationEnd.InOrder)
                    outputs.addLast(o)
                }
                else -> outputs.addLast(o)
            }
        }
    }

    private fun end(how: AssociationEnd) {
        if (life == Life.Running) life = Life.Over(how)
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ): Unit = Unit // [associate] begins, and a flush reads the path from the outlet, where it may change

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val on = d.on
        val payload = d.payload
        if (life is Life.Over || from != peer || on != local) return
        apply(association.handle(SctpEvent.DatagramReceived(payload), now.toInstant()))
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ): Unit = Unit // the packet is lost, and SCTP repairs that

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ): Unit =
        // A too-large refusal names a limit the next flush reads from the outlet; the association's own timers decide the rest.
        Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        if (on != local) return
        end(told.endedBy(AssociationEnd.LinkLost))
        commands.clear() // a message is its sender's until the association has read it
        while (transmits.isNotEmpty()) transmits.removeFirst().packet.freeIfNeeded()
        apply(association.close())
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        if (ending(running = false) { it == AssociationEnd.LinkLost }) return DatagramWake.Idle
        val instant = now.toInstant()
        val epoch = out.pathEpoch(local)
        if (seenEpoch != epoch) {
            seenEpoch = epoch
            val family = if (peer.family == PeerFamily.V6) PathAddressFamily.Ipv6 else PathAddressFamily.Ipv4
            val profile = SctpPathProfile.Assessed(PathIdentity(pathCount++), family, pathOverhead)
            apply(association.handle(SctpEvent.PathChanged(profile), instant))
        }
        // What one packet may be, read every flush: the limit can fall between two flushes, with a route change or without one.
        out.maxPayload(peer, local).fold(
            known = { apply(association.handle(SctpEvent.PacketLimit(SctpPacketLimit.Bytes(it.toIntOrThrow())), instant)) },
            unknown = {},
        )
        while (commands.isNotEmpty()) apply(association.handle(commands.removeFirst(), instant))
        val due = association.nextDeadline(instant)
        if (due != null && due <= instant) apply(association.handle(SctpEvent.TimerFired, instant))
        while (transmits.isNotEmpty()) {
            val packet = transmits.first().packet
            if (out.put(peer, local, packet) == Put.Full) break
            transmits.removeFirst().packet.freeIfNeeded() // put copied the packet; for a retained one this releases the view only
        }
        var wake = DatagramWake.Idle
        association.nextDeadline(instant)?.let { wake = wake.earlier(DatagramWake.at(it.toNanos())) }
        return wake
    }
}

private val ORIGIN: Instant = Instant.fromEpochSeconds(0)

private fun Nanos.toInstant(): Instant = ORIGIN + raw.nanoseconds

private fun Instant.toNanos(): Nanos = Nanos((this - ORIGIN).inWholeNanoseconds)
