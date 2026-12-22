@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedLink
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsMachine
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.ice.CandidateType
import com.ditchoom.webrtc.ice.ComponentId
import com.ditchoom.webrtc.ice.Foundation
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IceOutput
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.IceTransport
import com.ditchoom.webrtc.ice.TurnMachine
import com.ditchoom.webrtc.ice.TurnState
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpAssociation
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpOutput
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import com.ditchoom.webrtc.sctp.dcep.ChannelType
import com.ditchoom.webrtc.sctp.dcep.DataChannelDecodeResult
import com.ditchoom.webrtc.sctp.dcep.DataChannelMessage
import com.ditchoom.webrtc.sctp.dcep.Reliability
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Every position of the run, one datagram lost at a time: about a minute on the JVM, so it is the JVM's alone. */
class WholeStackEveryPositionTest : WholeStackScenarios() {
    @Test
    fun theDirectPathCarriesTheDataChannelWhicheverOneDatagramIsLost() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::directPath))
    }

    @Test
    fun aRelayOnlyPathCarriesTheDataChannelWhicheverOneDatagramIsLost() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::relayOnlyPath))
    }

    @Test
    fun anIceRestartAfterTheSelectedPairDiesMovesEveryMessageWhicheverOneDatagramIsLost() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::restartAfterTheSelectedPairDies))
    }

    @Test
    fun theSwitchToTheRelayWhenTheDirectPairDiesLosesNothingWhicheverOneDatagramIsLost() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::switchToTheRelayWhenTheDirectPairDies))
    }
}
