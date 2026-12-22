@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.udp.DarwinDatagramEngine
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi

/** POSIX datagram sockets: an end of a session talks to any peer, which a Network.framework connection does not. */
internal actual fun udpEngine(factory: BufferFactory): DatagramEngine = DarwinDatagramEngine(factory)
