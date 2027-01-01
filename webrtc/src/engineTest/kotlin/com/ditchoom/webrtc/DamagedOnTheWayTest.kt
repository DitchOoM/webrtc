package com.ditchoom.webrtc

import com.ditchoom.datagramsim.DamagedCopies
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** What arrives damaged counts as if it had not arrived: neither a check nor a channel is worse off for it. */
class DamagedOnTheWayTest {
    private fun ByteArray.isCheck() = this[0] in 0..3

    /** A DTLS record of an epoch with keys. */
    private fun ByteArray.isSealed() = this[0] !in 0..3 && !(this[0] in 20..23 && this[3] == 0.toByte() && this[4] == 0.toByte())

    /** A handshake record in clear text. Only the peer's proof tells it from the intact one, and only a few are looked at. */
    private fun ByteArray.isClearText() = this[0] == 22.toByte() && this[3] == 0.toByte() && this[4] == 0.toByte()

    private fun connects(
        copies: Int = 40,
        damages: (ByteArray) -> Boolean,
    ) = sessionTest {
        val net = testNet()
        val random = Random(7)
        val ways = ArrayList<DamagedCopies>()

        fun TestScope.on(ip: String): PeerConnection {
            val way = DamagedCopies(net.hostAt(addressOf(ip, 0).ip), random, copies, damages).also { ways += it }
            return webRtcIn(
                way,
                backgroundScope,
                { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ip, 0))) } },
            ).peerConnection().orFail()
        }
        val alice = on(ALICE)
        val bob = on(BOB)
        backgroundScope.launch { for (c in alice.localIceCandidates) bob.addIceCandidate(c).orFail() }
        backgroundScope.launch { for (c in bob.localIceCandidates) alice.addIceCandidate(c).orFail() }
        val chat = alice.createDataChannel("chat").orFail()
        bob.setRemoteDescription(alice.setLocalDescription().orFail()).orFail()
        alice.setRemoteDescription(bob.setLocalDescription().orFail()).orFail()
        chat.send("hello").orFail()
        val there = bob.incomingDataChannels.receive()
        assertEquals("hello", there.nextText())
        assertEquals(0, currentTime, "nothing had to be sent twice")
        testScheduler.advanceTimeBy(2.minutes)
        assertIs<PeerConnectionState.Connected>(alice.connectionState.value)
        there.send("still here").orFail()
        assertEquals("still here", chat.nextText())
        assertTrue(ways.all { it.handedIn >= copies }, "${ways.map { it.handedIn }}")
    }

    @Test
    fun checksGoOnPastDamagedOnes() = connects { it.isCheck() }

    @Test
    fun handshakesGoOnPastDamagedMessages() = connects(copies = 1) { it.isClearText() }

    @Test
    fun channelsGoOnPastDamagedRecords() = connects { it.isSealed() }
}
