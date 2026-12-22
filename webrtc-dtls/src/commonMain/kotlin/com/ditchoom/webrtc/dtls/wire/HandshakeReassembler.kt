package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory

/** DTLS handshake messages (RFC 6347 section 4.2.3) over a [BoundedReassembler]: `message_seq` order, one type per message. */
internal class HandshakeReassembler(
    bufferFactory: BufferFactory,
    limits: ReassemblyLimits = ReassemblyLimits(),
) {
    private val messages = BoundedReassembler(bufferFactory, limits)

    /** Whether the message of [fragment] was delivered already, which makes [fragment] a retransmission. */
    fun isRetransmission(fragment: HandshakeFragment): Boolean = messages.isDelivered(fragment.messageSeq)

    /** Feed one parsed [fragment]; the body of every delivered message is the receiver's to free. */
    fun offer(
        fragment: HandshakeFragment,
        origin: FragmentOrigin,
        deliver: (HandshakeMessage) -> Unit,
    ) = messages.offer(
        MessageFragment(
            sequence = fragment.messageSeq,
            kind = fragment.msgType.value,
            total = fragment.length,
            offset = fragment.fragmentOffset,
            origin = origin,
            bytes = fragment.fragmentBody,
        ),
    ) { deliver(HandshakeMessage(HandshakeType(it.kind), it.sequence, it.bytes)) }

    /** From here on only protected messages count: forget the clear text ones that wait for their turn. */
    fun discardUnauthenticated() = messages.discardUnauthenticated()

    fun close() = messages.close()
}
