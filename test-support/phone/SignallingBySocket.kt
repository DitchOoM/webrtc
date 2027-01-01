package com.ditchoom.webrtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.Socket

/**
 * What a phone under test and its peer on a computer tell each other, over one TCP connection. IPv4 candidates only: a network that comes back has its
 * IPv4 address again, and an IPv6 address of its own making is another one each time.
 */
internal class SignallingBySocket(
    private val socket: Socket,
    /** An address of this side, and what the other side knows it as. */
    private val knownAs: Pair<String, String> = "" to "",
) {
    private val out = DataOutputStream(socket.getOutputStream())
    private val inbox = DataInputStream(socket.getInputStream())
    private val one = Mutex()

    private suspend fun say(vararg fields: String) =
        withContext(Dispatchers.IO) {
            one.withLock {
                out.writeInt(fields.size)
                fields.forEach(out::writeUTF)
                out.flush()
            }
        }

    suspend fun send(description: Description) =
        say(
            description.typeName,
            description.sdp
                .lineSequence()
                .filter { !it.startsWith("a=candidate:") || it.isOfIpv4 }
                .joinToString("\r\n") { if (it.startsWith("a=candidate:")) it.asKnown() else it },
        )

    private val String.isOfIpv4: Boolean get() = split(' ').getOrNull(ADDRESS)?.contains(':') != true

    private fun String.asKnown() = split(' ').joinToString(" ") { if (it == knownAs.first) knownAs.second else it }

    /** Reads for [pc], and answers its offers, until the other side hangs up. */
    fun serve(
        scope: CoroutineScope,
        pc: PeerConnection,
    ) {
        scope.launch {
            pc.localIceCandidates.receiveAsFlow().collect {
                val c = it.toInit()
                if (c.candidate.isOfIpv4) {
                    say(
                        "candidate",
                        c.candidate.asKnown(),
                        c.sdpMid ?: "",
                        c.sdpMLineIndex?.toString() ?: "",
                        c.usernameFragment ?: "",
                    )
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val f = List(inbox.readInt()) { inbox.readUTF() }
                    if (f[0] == "candidate") {
                        IceCandidateInit(f[1], f[2].ifEmpty { null }, f[3].toIntOrNull(), f[4].ifEmpty { null })
                            .toTrickle()
                            .fold(
                                { trickle ->
                                    pc.addIceCandidate(trickle).fold({ }, { over -> println("signalling after the end: $over") })
                                },
                                { unusable -> println("the other side sent a candidate nothing can be made of: $unusable") },
                            )
                    } else {
                        Description.of(f[0], f[1]).fold({ description ->
                            pc.setRemoteDescription(description).fold({
                                if (description is Description.Offer) pc.setLocalDescription().fold({ send(it) }, { })
                            }, { over -> println("signalling after the end: $over") })
                        }, { over -> println("the other side sent a description nothing can be made of: $over") })
                    }
                }
            } catch (_: EOFException) {
                // The other side has hung up.
            } catch (_: IOException) {
                // This one has.
            }
        }
    }

    fun close() = socket.close()

    private companion object {
        /** RFC 8839 section 5.1: foundation, component, transport and priority come before it. */
        const val ADDRESS = 4
    }
}
