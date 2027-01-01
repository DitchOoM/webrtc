package com.ditchoom.webrtc

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SignalingState
import kotlin.test.assertIs
import kotlin.test.fail

/** The failure a call answered, or null when it worked. */
internal fun <F : Failure> Outcome<*, F>.failureOrNull(): F? = fold({ null }, { it })

/** What the call answers when it fails; a call that works fails the test. */
internal inline fun failureOf(
    message: String? = null,
    block: () -> Outcome<*, Failure>,
): Failure = block().fold({ fail("${message ?: "the call"} worked, and it should not have") }, { it })

internal inline fun wrongStateOf(
    message: String? = null,
    block: () -> Outcome<*, Failure>,
): JsepError = assertIs<WrongState>(failureOf(message, block), message).why

internal inline fun unusableOf(
    message: String? = null,
    block: () -> Outcome<*, Failure>,
): SdpRejectReason = assertIs<UnusableDescription>(failureOf(message, block), message).why

/** The state that did not take a description, whether it was ours to know ([WrongState]) or came from the peer ([UnusableDescription]). */
internal inline fun refusingStateOf(
    message: String? = null,
    block: () -> Outcome<*, Failure>,
): SignalingState =
    when (val failure = failureOf(message, block)) {
        is WrongState -> assertIs<JsepError.InvalidTransition>(failure.why, message).from
        is UnusableDescription -> assertIs<SdpRejectReason.OutOfTurn>(failure.why, message).state
        else -> fail("$message: $failure")
    }

/** The connection or the channel was closed, by either side: a test that runs on meets this when it is over. */
internal fun Failure.isClosing(): Boolean =
    (this is Ended && end is ConnectionEnd.Closed) ||
        (this is ChannelOver && (end is ChannelEnd.Closed || end is ChannelEnd.ConnectionEnded))

/** The path to the peer failed, which is the network's matter and no mistake of the caller. */
internal fun Failure.isLostPath(): Boolean =
    this is PathLost || (this is Ended && end is ConnectionEnd.Failed) || (this is ChannelOver && end is ChannelEnd.Failed)
