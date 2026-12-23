package com.ditchoom.webrtc.samples

import com.ditchoom.webrtc.Description
import com.ditchoom.webrtc.IceCandidateInit
import com.ditchoom.webrtc.IceTrickle
import com.ditchoom.webrtc.toInit
import com.ditchoom.webrtc.typeName
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/** What crosses the application's own signalling. How it gets to the peer (a WebSocket, a push message, a QR code) is the application's. */
sealed interface Signal {
    class Describe(
        val description: Description,
    ) : Signal

    class Trickle(
        val candidate: IceTrickle,
    ) : Signal
}

/** A way to the peer and back. */
class Signaling(
    private val out: Channel<String>,
    private val inbox: ReceiveChannel<String>,
) {
    suspend fun send(description: Description) = out.send(listOf("description", description.typeName, description.sdp).joinToString(FIELD))

    suspend fun send(candidate: IceTrickle) {
        val c = candidate.toInit()
        out.send(listOf("candidate", c.candidate, c.sdpMid ?: "", c.sdpMLineIndex ?: "", c.usernameFragment ?: "").joinToString(FIELD))
    }

    /** What the peer sent, until it hangs up. */
    suspend fun receiveEach(handle: suspend (Signal) -> Unit) {
        for (message in inbox) handle(read(message))
    }

    private fun read(message: String): Signal {
        val f = message.split(FIELD)
        if (f[0] == "description") return Signal.Describe(Description.of(f[1], f[2]))
        val (_, line, mid, index, ufrag) = f
        val init = IceCandidateInit(line, mid.ifEmpty { null }, index.toIntOrNull(), ufrag.ifEmpty { null })
        return Signal.Trickle(init.toTrickle())
    }

    companion object {
        private const val FIELD = "\u001f"

        /** Two ends of one connection, for peers in one process. */
        fun pair(): Pair<Signaling, Signaling> {
            val there = Channel<String>(Channel.UNLIMITED)
            val back = Channel<String>(Channel.UNLIMITED)
            return Signaling(there, back) to Signaling(back, there)
        }
    }
}
