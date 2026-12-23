package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.sctp.association.SctpFailureReason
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
    fun webrtc_exception_preserves_the_typed_ice_cause() {
        val e = WebRtcException(PeerConnectionFailureReason.Ice(IceFailureReason.AllPairsFailed(3)).kind())
        val network = assertIs<WebRtcErrorKind.Network>(e.kind)
        val ice = assertIs<PeerConnectionFailureReason.Ice>(network.why) // rich cause preserved, not flattened
        assertIs<IceFailureReason.AllPairsFailed>(ice.why)
        assertTrue(e.message!!.contains("AllPairsFailed"))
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
                PeerConnectionFailureReason.Dtls(DtlsFailureReason.FingerprintMismatch),
                PeerConnectionFailureReason.Dtls(DtlsFailureReason.HandshakeFailure),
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
        val silence = PeerConnectionFailureReason.Dtls(DtlsFailureReason.HandshakeTimeout)
        assertEquals<WebRtcErrorKind>(WebRtcErrorKind.Closed(Side.Here), ConnectionEnd.Closed(Side.Here).kind())
        assertEquals<WebRtcErrorKind>(WebRtcErrorKind.Closed(Side.Peer), ConnectionEnd.Closed(Side.Peer).kind())
        assertEquals<WebRtcErrorKind>(WebRtcErrorKind.Peer.Failed(abort), ConnectionEnd.Failed(abort).kind())
        assertEquals<WebRtcErrorKind>(WebRtcErrorKind.Network(silence), ConnectionEnd.Failed(silence).kind())
    }
}
