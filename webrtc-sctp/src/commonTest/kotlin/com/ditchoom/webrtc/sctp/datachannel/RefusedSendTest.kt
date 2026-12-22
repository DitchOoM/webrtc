package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.run
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A send or an open whose buffer cannot be had fails with the loop's turn, and its caller is told and does not wait for ever. */
class RefusedSendTest {
    private class NoMemory : Exception("no memory")

    private class Refusing : BufferFactory by BufferFactory.Default {
        var refuses = false

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = if (refuses) throw NoMemory() else BufferFactory.Default.allocate(size, byteOrder)
    }

    private val a = PeerKey.v4(5000, 0x0A000001L)
    private val b = PeerKey.v4(5001, 0x0A000002L)

    @Test
    fun itsCallerIsTold() =
        runTest {
            for (call in listOf("send", "open")) {
                val net = VirtualDatagramNet(BufferFactory.Default)
                val memory = Refusing()

                fun host(
                    local: PeerKey,
                    peer: PeerKey,
                    role: SctpRole,
                    config: SctpConfig,
                ): Pair<DataChannelMachine, DatagramHost> {
                    val shape = SctpPathShape(PathAddressFamily.Ipv4, PathOverheadBytes(28))
                    val machine = DataChannelMachine(local, peer, { shape }, role, config, errorDetection = TransportErrorDetection.CrcOnly)
                    return machine to DatagramHost(machine, BufferFactory.Default).also { it.add(local, net.link(local)) }
                }
                val (client, clientHost) = host(a, b, SctpRole.Client, SctpConfig(bufferFactory = memory))
                val (_, serverHost) = host(b, a, SctpRole.Server, SctpConfig())
                val opening = async { client.open(DataChannelConfig(label = "chat")) }
                testScheduler.runCurrent()
                assertTrue(net.run(listOf(clientHost, serverHost)) { client.state.value == SctpAssociationState.Established })
                testScheduler.runCurrent()
                val channel = opening.await()

                val result =
                    async {
                        runCatching {
                            if (call == "send") {
                                val bytes = BufferFactory.Default.allocate(1.bytes, ByteOrder.BIG_ENDIAN)
                                bytes.writeByte(1)
                                bytes.resetForRead()
                                channel.send(DataChannelPayload.Binary(bytes))
                            } else {
                                client.open(DataChannelConfig(label = "another"))
                            }
                        }
                    }
                testScheduler.runCurrent()
                memory.refuses = true
                assertFailsWith<NoMemory> { clientHost.turn(net.now) }
                testScheduler.runCurrent()
                assertTrue(result.isCompleted, call)
                val failure = result.await().exceptionOrNull()
                if (call ==
                    "send"
                ) {
                    assertEquals(MessageFate.NotSent, assertIs<SendFailedException>(failure).fate)
                } else {
                    assertIs<SctpClosedException>(failure)
                }
            }
        }
}
