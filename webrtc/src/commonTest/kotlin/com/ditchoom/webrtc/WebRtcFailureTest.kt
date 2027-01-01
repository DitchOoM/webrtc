package com.ditchoom.webrtc

import com.ditchoom.outcome.FailureKind
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.SctpFailureReason
import com.ditchoom.webrtc.sctp.datachannel.DataChannelOpenRefusal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The W6 error sweep (HANDOFF step 4): every WebRTC failure surfaces as one exception type carrying a
 * **typed** cause that composes the sub-layer sealed reason unchanged — so a caller catches one type and
 * still recovers the exact ICE/DTLS/SCTP condition, and `when` is exhaustive at every level (directive #3).
 */
class WebRtcFailureTest {
    @Test
    fun a_failure_of_a_call_preserves_the_typed_ice_cause() {
        val failure = Ended(ConnectionEnd.Failed(PeerConnectionFailureReason.Ice(IceFailureReason.AllPairsFailed(3))))
        val end = assertIs<ConnectionEnd.Failed>(failure.end)
        val ice = assertIs<PeerConnectionFailureReason.Ice>(end.why) // rich cause preserved, not flattened
        assertIs<IceFailureReason.AllPairsFailed>(ice.why)
        assertEquals(FailureKind.noConnection, failure.kind)
        assertTrue(failure.toString().contains("AllPairsFailed"))
    }

    @Test
    fun failure_reasons_are_exhaustive_and_describe_themselves() {
        val reasons: List<PeerConnectionFailureReason> =
            listOf(
                PeerConnectionFailureReason.Ice(IceFailureReason.NoCandidatePairs),
                PeerConnectionFailureReason.Ice(IceFailureReason.ConsentExpired),
                PeerConnectionFailureReason.HostAddressesWithheld(
                    WithheldReason.NoNames(MdnsDeclineReason.GroupUnavailable),
                    IceFailureReason.NoCandidatePairs,
                ),
                PeerConnectionFailureReason.Dtls(DtlsEnd.Failed.Peer.Unverified.OtherCertificate),
                PeerConnectionFailureReason.Dtls(DtlsEnd.Failed.Peer.NotAgreed.NothingFits),
                PeerConnectionFailureReason.Sctp(SctpFailureReason.HandshakeTimeout),
                PeerConnectionFailureReason.Sctp(SctpFailureReason.AbortReceived),
                PeerConnectionFailureReason.BrowserFailed,
                PeerConnectionFailureReason.Internal(IllegalStateException("inside")),
            )
        for (r in reasons) {
            // Exhaustive `when` with no else — adding a variant is a compile error until handled.
            val label =
                when (r) {
                    is PeerConnectionFailureReason.Ice -> "ice"
                    is PeerConnectionFailureReason.HostAddressesWithheld -> "not told"
                    is PeerConnectionFailureReason.Dtls -> "dtls"
                    is PeerConnectionFailureReason.Sctp -> "sctp"
                    PeerConnectionFailureReason.BrowserFailed -> "browser"
                    is PeerConnectionFailureReason.Internal -> "internal"
                }
            assertTrue(label.isNotEmpty())
            assertTrue(r.description.isNotEmpty())
        }
    }

    /** An end says whose matter it was, whichever call meets it. */
    @Test
    fun every_end_has_its_kind() {
        val abort = PeerConnectionFailureReason.Sctp(SctpFailureReason.AbortReceived)
        val silence = PeerConnectionFailureReason.Dtls(DtlsEnd.Failed.NoAnswer)
        assertEquals(FailureKind.stopped, Ended(ConnectionEnd.Closed(Side.Here)).kind)
        assertEquals(FailureKind.noConnection, Ended(ConnectionEnd.Closed(Side.Peer)).kind)
        assertEquals(FailureKind.peerBroken, Ended(ConnectionEnd.Failed(abort)).kind)
        assertEquals(FailureKind.noConnection, Ended(ConnectionEnd.Failed(silence)).kind)
        assertEquals(FailureKind.stopped, ChannelOver(ChannelEnd.Closed(Side.Here)).kind)
        assertEquals(FailureKind.declined, ChannelOver(ChannelEnd.Refused(DataChannelOpenRefusal.StreamIdInUse(StreamId(7)))).kind)
    }
}
