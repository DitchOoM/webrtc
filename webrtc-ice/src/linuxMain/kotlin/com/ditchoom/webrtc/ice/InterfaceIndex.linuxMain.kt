package com.ditchoom.webrtc.ice

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.datagram.Via
import platform.posix.if_nametoindex

internal actual fun indexesOf(ids: Set<NetworkId>): Map<NetworkId, Via> =
    ids
        .associateWith { if_nametoindex(it.value) }
        .filterValues { it != 0u }
        .mapValues { Via.of(InterfaceIndex(it.value.toLong())) }
