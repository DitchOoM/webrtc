package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceivedDatagram

/** The part of a UDP port that is this library's: a port that others use as well, or not. Whoever opened the port closes it. */
@InternalIceApi
public interface SharedPortChannel {
    /** Where the port is bound; its address may be the wildcard of a family. */
    public val local: SocketAddress

    /** What one datagram may carry at most. */
    public val maxPayload: ByteCount

    /** Hands every datagram to [each], lent for the call, until the port ends or [detach] is called. Once. */
    public suspend fun receiveEach(each: (ReceivedDatagram) -> Unit)

    /** Sends without waiting. One call at a time. */
    public fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        way: SendWay,
    ): DatagramSend

    /** How to send from [from], and whether a router may cut what is sent. Made once for each and kept. */
    public fun way(
        from: IpAddress,
        fragmentation: EndFragmentation,
    ): SendWay

    /** Takes nothing more from the port, which goes on for its other users. */
    public fun detach()
}

/** What a [SharedPortChannel] keeps of how it is to send. */
@InternalIceApi
public interface SendWay {
    /** As the system does by itself. */
    @InternalIceApi
    public object Default : SendWay
}
