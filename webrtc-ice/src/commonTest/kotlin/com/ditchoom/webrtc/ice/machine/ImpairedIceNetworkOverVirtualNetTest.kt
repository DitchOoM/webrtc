@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.ImpairedIceNetwork
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.PlacedImpairment
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.serveOn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The impairment of the test support on the virtual net: what a schedule of fates does to a hundred datagrams, with no draw. The
 * losses sit at numbers the schedule names, a delay that differs from one datagram to the next reorders, and a duplicate arrives
 * twice. The same schedule gives the same trace on every run.
 */
class ImpairedIceNetworkOverVirtualNetTest {
    private val factory = BufferFactory.Default
    private val a = TransportAddress(IpAddress.V4(0x0A000001u), 4000u)
    private val b = TransportAddress(IpAddress.V4(0x0A000002u), 5000u)

    private fun TestScope.net() = VirtualIceNetwork(factory) { currentTime * 1_000_000 }

    /** Sends 100 one-byte datagrams, number 0 to 99, from a to b through [impairment]; returns what b got, in arrival order. */
    private suspend fun TestScope.hundred(
        impairment: PlacedImpairment,
        counters: (ImpairedIceNetwork) -> Unit = {},
    ): List<Int> {
        val net = ImpairedIceNetwork(net(), factory, impairment)
        val peerA = PayloadPeer(a.toPeerKey(), b.toPeerKey())
        val peerB = PayloadPeer(b.toPeerKey(), a.toPeerKey())
        val loopA = net.serveOn(backgroundScope, peerA, factory, a)
        net.serveOn(backgroundScope, peerB, factory, b)
        loopA.post(LoopCommand { _, _ -> for (i in 0 until 100) peerA.send(byteArrayOf(i.toByte())) })
        delay(10_000)
        counters(net)
        return peerB.received.map { it.bytes.single().toInt() }
    }

    @Test
    fun theLossesSitAtTheNumbersTheScheduleNamesAndNothingElseIsLost() =
        runTest {
            var lost = 0
            val got = hundred(PlacedImpairment(loss = 0.1)) { lost = it.lost }
            assertEquals(10, lost)
            assertEquals(
                (0 until 100).filter { (it + 1) % 10 != 0 },
                got,
                "datagrams 9, 19, ... 99 are the ones lost; the rest arrive in order",
            )
        }

    @Test
    fun aDelayThatDiffersFromOneDatagramToTheNextReordersButLosesAndDuplicatesNothing() =
        runTest {
            var lost = 0
            var duplicated = 0
            val got =
                hundred(PlacedImpairment(minDelayNanos = 5_000_000, maxDelayNanos = 40_000_000)) {
                    lost = it.lost
                    duplicated =
                        it.duplicated
                }
            assertEquals(0, lost)
            assertEquals(0, duplicated)
            assertEquals((0 until 100).toSet(), got.toSet())
            assertEquals(100, got.size)
            assertNotEquals((0 until 100).toList(), got, "the arrival order is not the sending order")
        }

    @Test
    fun aDuplicateArrivesTwiceAndEveryDatagramAtLeastOnce() =
        runTest {
            var duplicated = 0
            val got =
                hundred(PlacedImpairment(duplicate = 0.5, minDelayNanos = 1_000_000, maxDelayNanos = 9_000_000)) {
                    duplicated =
                        it.duplicated
                }
            assertEquals(50, duplicated)
            assertEquals(150, got.size)
            assertEquals((0 until 100).toSet(), got.toSet())
            assertTrue(got.groupBy { it }.values.count { it.size == 2 } == 50)
        }

    @Test
    fun aPatternWithAnEndLosesNothingAfterIt() =
        runTest {
            var lost = 0
            val got = hundred(PlacedImpairment(loss = 0.5, lossEndsAfter = 20)) { lost = it.lost }
            assertEquals(10, lost)
            assertEquals(
                (0 until 100).filter { it >= 20 || it % 2 == 0 },
                got,
                "only the first 20 datagrams are placed: 1, 3, ... 19 are lost",
            )
        }

    @Test
    fun theSameScheduleGivesTheSameTrace() =
        runTest {
            val schedule = PlacedImpairment(loss = 0.2, duplicate = 0.1, minDelayNanos = 2_000_000, maxDelayNanos = 30_000_000)
            assertEquals(hundred(schedule), hundred(schedule))
        }

    /**
     * A held datagram is the bytes as they were sent. The sender writes every datagram into the one send buffer its end lends it,
     * and the link holds the earlier ones for a while; where the bytes the link read are a view of that memory (js), the held
     * ones would turn into later ones. Eight datagrams of eight bytes, each filled with its own number, all held, arrive as sent.
     */
    @Test
    fun aHeldDatagramStaysAsItWasSentWhenTheSendersBufferIsReused() =
        runTest {
            val net = ImpairedIceNetwork(net(), factory, PlacedImpairment(minDelayNanos = 5_000_000, maxDelayNanos = 40_000_000))
            val peerA = PayloadPeer(a.toPeerKey(), b.toPeerKey())
            val peerB = PayloadPeer(b.toPeerKey(), a.toPeerKey())
            val loopA = net.serveOn(backgroundScope, peerA, factory, a)
            net.serveOn(backgroundScope, peerB, factory, b)
            loopA.post(LoopCommand { _, _ -> for (i in 1..8) peerA.send(ByteArray(8) { i.toByte() }) })
            delay(10_000)
            assertEquals(8, peerB.received.size)
            for (arrival in peerB.received) {
                assertEquals(1, arrival.bytes.toSet().size, "one datagram is one number, never a mix: ${arrival.bytes.toList()}")
            }
            assertEquals((1..8).toSet(), peerB.received.map { it.bytes[0].toInt() }.toSet())
        }
}
