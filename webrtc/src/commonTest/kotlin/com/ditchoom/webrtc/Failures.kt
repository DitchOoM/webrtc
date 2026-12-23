package com.ditchoom.webrtc

import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SignalingState
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.fail

/** What the one exception of the library says when [block] throws it. */
internal inline fun kindOf(
    message: String? = null,
    block: () -> Unit,
): WebRtcErrorKind = assertFailsWith<WebRtcException>(message, block).kind

internal inline fun wrongStateOf(
    message: String? = null,
    block: () -> Unit,
): JsepError = assertIs<WebRtcErrorKind.UsedWrongly.WrongState>(kindOf(message, block), message).why

internal inline fun unusableOf(
    message: String? = null,
    block: () -> Unit,
): SdpRejectReason = assertIs<WebRtcErrorKind.Peer.UnusableDescription>(kindOf(message, block), message).why

/** The state that did not take a description, whether it was ours to know (`UsedWrongly`) or came from the peer. */
internal inline fun refusingStateOf(
    message: String? = null,
    block: () -> Unit,
): SignalingState =
    when (val kind = kindOf(message, block)) {
        is WebRtcErrorKind.UsedWrongly.WrongState -> assertIs<JsepError.InvalidTransition>(kind.why, message).from
        is WebRtcErrorKind.Peer.UnusableDescription -> assertIs<SdpRejectReason.OutOfTurn>(kind.why, message).state
        else -> fail("$message: $kind")
    }
