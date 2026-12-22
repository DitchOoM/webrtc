package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory

/** DTLS handshake messages (RFC 6347 section 4.2.3) over a [BoundedReassembler]: the number is `message_seq`, the kind the type. */
internal class HandshakeReassembler(
    bufferFactory: BufferFactory,
    order: DeliveryOrder,
    limits: ReassemblyLimits = ReassemblyLimits(),
) {
    private val messages = BoundedReassembler(bufferFactory, limits, order)

    /** Whether the message of [fragment] was delivered already, which makes [fragment] a retransmission. */
    fun isRetransmission(fragment: HandshakeFragment): Boolean = messages.isDelivered(fragment.messageSeq)

    /** Feed one parsed [fragment]; the body of every delivered message is the receiver's to free. */
    fun offer(
        fragment: HandshakeFragment,
        deliver: (HandshakeMessage) -> Unit,
    ) = messages.offer(
        MessageFragment(
            sequence = fragment.messageSeq,
            kind = fragment.msgType.value,
            total = fragment.length,
            offset = fragment.fragmentOffset,
            bytes = fragment.fragmentBody,
        ),
    ) { deliver(HandshakeMessage(HandshakeType(it.kind), it.sequence, it.bytes)) }

    fun close() = messages.close()
}
