package com.ditchoom.webrtc

import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpRejectReason
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** What the one exception of the library says when [block] throws it. */
internal inline fun kindOf(
    message: String? = null,
    block: () -> Unit,
): WebRtcErrorKind = assertFailsWith<WebRtcException>(message, block).kind

internal inline fun wrongStateOf(
    message: String? = null,
    block: () -> Unit,
): JsepError = assertIs<WebRtcErrorKind.UsedWrongly.WrongState>(kindOf(message, block), message).error

internal inline fun unusableOf(
    message: String? = null,
    block: () -> Unit,
): SdpRejectReason = assertIs<WebRtcErrorKind.UsedWrongly.UnusableDescription>(kindOf(message, block), message).reason
