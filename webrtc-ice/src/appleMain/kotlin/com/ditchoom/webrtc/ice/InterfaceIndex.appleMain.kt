package com.ditchoom.webrtc.ice

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.datagram.Via
import platform.posix.if_nametoindex

internal actual fun indexOf(id: NetworkId): Via {
    val index = if_nametoindex(id.value)
    return if (index == 0u) Via.Unknown else Via.of(InterfaceIndex(index.toLong()))
}
