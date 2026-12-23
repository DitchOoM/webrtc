package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** What had arrived when the peer ended the connection is the application's to read, until it closes the connection itself. */
class UnreadAtTheEndTest {
    private fun TestScope.on(
        net: VirtualIceNetwork,
        ip: String,
    ) = webRtcIn(net, backgroundScope, { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ip, 0))) } }).peerConnection()

    private class Two(
        val alice: PeerConnection,
        val bob: PeerConnection,
        val ours: DataChannel,
    )

    /** Alice has sent three messages, and Bob has read none. */
    private suspend fun TestScope.connected(): Two {
        val net = testNet()
        val alice = on(net, ALICE)
        val bob = on(net, BOB)
        backgroundScope.launch { for (c in alice.localIceCandidates) bob.addIceCandidate(c) }
        backgroundScope.launch { for (c in bob.localIceCandidates) alice.addIceCandidate(c) }
        val ours = alice.createDataChannel("file")
        bob.setRemoteDescription(alice.setLocalDescription())
        alice.setRemoteDescription(bob.setLocalDescription())
        for (i in 1..3) ours.send("$i")
        return Two(alice, bob, ours)
    }

    @Test
    fun aReaderThatIsLateStillGetsWhatHadArrived() =
        sessionTest {
            val two = connected()
            two.ours.close()
            val theirs = two.bob.incomingDataChannels.receive()
            two.alice.close()
            two.bob.connectionState.first { it is PeerConnectionState.Closed }
            testScheduler.runCurrent()
            val got = ArrayList<String>()
            val end = theirs.receiveEach { got += (it as ReceivedMessage.Text).text }
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), end)
            assertEquals(listOf("1", "2", "3"), got)
            two.bob.close()
            assertEquals<ChannelEnd>(
                ChannelEnd.Closed(Side.Peer),
                theirs.receiveEach { fail("handed over") },
                "it was all, before and after",
            )
        }

    /** The application is leaving: nothing is handed to it any more, and it is not told that this was all. */
    @Test
    fun afterOurOwnCloseNothingIsHandedOver() =
        sessionTest {
            val two = connected()
            val theirs = two.bob.incomingDataChannels.receive()
            two.bob.close()
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), theirs.receiveEach { fail("handed over") })
        }

    /** The peer had closed the channel after everything it sent, and we gave some of that back unread. */
    @Test
    fun whatWeGaveBackUnreadWasNotAll() =
        sessionTest {
            val two = connected()
            two.ours.close()
            val theirs = two.bob.incomingDataChannels.receive()
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), theirs.awaitClosed())
            assertEquals("1", theirs.nextText())
            two.bob.close()
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), theirs.receiveEach { fail("handed over") })
        }

    /** The same when it is the channel that we close. */
    @Test
    fun closingAChannelThatThePeerHasClosedEndsTheReading() =
        sessionTest {
            val two = connected()
            two.ours.close()
            val theirs = two.bob.incomingDataChannels.receive()
            theirs.awaitClosed()
            theirs.close()
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Here), theirs.receiveEach { fail("handed over") })
        }
}
