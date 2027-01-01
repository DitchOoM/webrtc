@file:OptIn(InternalIoApi::class)

package com.ditchoom.webrtc

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.VirtualPort
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.CheckLimit
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.SendWay
import com.ditchoom.webrtc.ice.SharedPortNetwork
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The connections of a server have one limit of their checks together, and each has its share of it. Here the peer of one has 300 addresses, and that
 * of the other has not heard of the server's, so there it is the server that asks first, in its turn.
 */
class ShareOfTheCheckLimitTest {
    private val limit = CheckLimit()

    private suspend fun TestScope.connected(
        server: IceNetwork,
        port: Int,
        net: VirtualIceNetwork,
        ip: String,
    ): String {
        val far = session(backgroundScope, server, hostAt(SERVER, port), limit = limit)
        val near = session(backgroundScope, net, hostAt(ip, 5000))
        backgroundScope.launch { far.hearAll(near.localIceCandidates) }
        near.createDataChannel("chat").orFail()
        near.offerTo(far)
        val answer = far.answerTo(near)
        TwoPeers.connected(near)
        TwoPeers.connected(far)
        return answer
    }

    private fun check(answer: String): ReadBuffer {
        val password = valueOf(answer, "a=ice-pwd:")
        val key = BufferFactory.Default.allocate(password.length.bytes)
        for (c in password) key.writeByte(c.code.toByte())
        key.resetForRead()
        return StunMessageBuilder
            .of(StunClass.Request, StunMethod.Binding, TransactionId.fresh(), BufferFactory.Default)
            .addText(StunAttributeType.Username, "${ufragOf(answer)}:mine")
            .addUInt(PRIORITY, 1u)
            .addULong(ICE_CONTROLLING, 1uL)
            .addMessageIntegrity(key)
            .addFingerprint()
            .encode()
    }

    private suspend fun TestScope.assertAnotherConnectsAtOnce(connect: suspend () -> Unit) {
        testScheduler.runCurrent()
        val from = currentTime
        connect()
        assertTrue(currentTime - from <= 60, "after ${currentTime - from} ms")
    }

    @Test
    fun onOneSharedPort() =
        sessionTest {
            val net = testNet()
            val port = VirtualPort(net, addressOf(SERVER, 443), BufferFactory.Default)
            val server = SharedPortNetwork(net, port, BufferFactory.Default, backgroundScope.coroutineContext)
            untilTheEnd().coroutineContext.job.invokeOnCompletion { server.close() }
            val answer = connected(server, 443, net, ASKING)
            repeat(CHECKS) {
                port.arrives(SocketAddress(IpAddress(ASKING), Port(FIRST_ASKING + it)), check(answer))
                if (it % 100 == 99) testScheduler.runCurrent()
            }
            assertAnotherConnectsAtOnce { connected(server, 443, net, OTHER) }
        }

    @Test
    fun onSocketsOfTheirOwn() =
        sessionTest {
            val net = testNet()
            val answer = connected(net, 6001, net, ASKING)
            val asking = List(CHECKS) { VirtualPort(net, addressOf(ASKING, FIRST_ASKING + it), BufferFactory.Default) }
            net.net.dropRule = VirtualDatagramNet.DropRule { _, to, _ -> to.port >= FIRST_ASKING } // nobody reads what comes back there
            for ((i, from) in asking.withIndex()) {
                from.send(SocketAddress(IpAddress(SERVER), Port(6001)), check(answer), SendWay.Default)
                if (i % 50 == 49) testScheduler.runCurrent()
            }
            assertAnotherConnectsAtOnce { connected(net, 6002, net, OTHER) }
            for (from in asking) {
                from.detach()
                from.next { }
            }
        }

    private companion object {
        const val SERVER = "203.0.113.1"
        const val ASKING = "10.0.0.66"
        const val OTHER = "10.0.0.7"
        const val CHECKS = 300
        const val FIRST_ASKING = 10_000
        val PRIORITY = StunAttributeType(0x0024u)
        val ICE_CONTROLLING = StunAttributeType(0x802Au)
    }
}
