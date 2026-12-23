package com.ditchoom.webrtc.ice

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.datagram.Via
import java.net.NetworkInterface
import java.net.SocketException

/** One listing for all of them: asking for one interface takes the system as long. The JDK says -1 of an interface without an index. */
internal actual fun indexesOf(ids: Set<NetworkId>): Map<NetworkId, Via> =
    try {
        NetworkInterface
            .getNetworkInterfaces()
            ?.asSequence()
            .orEmpty()
            .filter { it.index > 0 && NetworkId(it.name) in ids }
            .associate { NetworkId(it.name) to Via.of(InterfaceIndex(it.index.toLong())) }
    } catch (
        @Suppress("SwallowedException") e: SocketException,
    ) {
        emptyMap() // asked for again with the next message
    }
