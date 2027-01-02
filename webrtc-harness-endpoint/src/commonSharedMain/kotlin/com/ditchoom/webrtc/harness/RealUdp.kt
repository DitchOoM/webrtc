@file:OptIn(ExperimentalDatagramApi::class, InternalSocketApi::class, ExperimentalIoApi::class, EngineApi::class)

package com.ditchoom.webrtc.harness

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Stack
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.udp.UdpSocket
import com.ditchoom.webrtc.ice.transportAddressOrNull
import com.ditchoom.webrtc.stun.TransportAddress

/** Resolves a compose service name or an IP literal. */
internal suspend fun resolveAddress(
    host: String,
    port: Int,
): TransportAddress = resolved(host, port).let { addressOf(it.ip.toString(), it.port.number) }

private suspend fun resolved(
    host: String,
    port: Int,
): SocketAddress = UdpSocket.resolve(Host(host), Port(port)).getOrElse { error("$host: $it") }

internal fun addressOf(
    ip: String,
    port: Int,
): TransportAddress = transportAddressOrNull(ip, port) ?: error("not an IP address: $ip port $port")

/** What [UdpSignaling] talks through. One consumer at a time. */
internal interface MailboxSocket {
    /** Whether [request] went out. A datagram that did not is retried like one that was lost. */
    fun send(request: ReadBuffer): Boolean

    /** The next reply that can be read, or null when the socket has closed. */
    suspend fun receive(): MailboxResponse?

    fun close()
}

/** A socket of its own to the rendezvous, on a port the system chooses: from its ephemeral range, where the peer's fixed ports are not. */
internal class UdpMailboxSocket private constructor(
    private val socket: AnyPeerDatagramChannel,
    private val rendezvous: SocketAddress,
) : MailboxSocket {
    override fun send(request: ReadBuffer): Boolean =
        try {
            when (val sent = socket.send(rendezvous, request)) {
                DatagramSend.Sent -> true
                is DatagramSend.Dropped -> refused(sent)
                is DatagramSend.Failed -> refused(sent)
            }
        } catch (
            // The interface-swap lanes take the route to the rendezvous away in the middle of a run.
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            refused(e)
        }

    private fun refused(why: Any): Boolean {
        println("[harness] signaling send refused (retrying): $why")
        return false
    }

    override suspend fun receive(): MailboxResponse? {
        while (true) {
            when (val got = socket.receive { read(it.payload.copy()) }) {
                is DatagramReceipt.Closed -> return null
                is DatagramReceipt.Received -> (got.value as? Read.Reply)?.let { return it.response }
            }
        }
    }

    private sealed interface Read {
        class Reply(
            val response: MailboxResponse,
        ) : Read

        data object NotAReply : Read
    }

    private fun read(payload: ReadBuffer): Read =
        try {
            Read.Reply(MailboxResponseCodec.decode(payload, DecodeContext.Empty))
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
        ) {
            Read.NotAReply
        }

    override fun close() = socket.close()

    companion object {
        /** Bound in the rendezvous' own family: a v4 socket drops what is sent to a v6 address without a word. */
        suspend fun open(
            host: String,
            port: Int,
        ): UdpMailboxSocket {
            val rendezvous = resolved(host, port)
            val stack = if (rendezvous.ip.family == IpFamily.V6) Stack.V6Only else Stack.V4Only
            return UdpMailboxSocket(UdpSocket.bind(BindTo.anyAddress(LocalPort.Ephemeral, stack)), rendezvous)
        }
    }
}
