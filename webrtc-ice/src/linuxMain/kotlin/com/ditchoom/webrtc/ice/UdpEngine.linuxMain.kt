@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.PosixDatagramEngine

/** POSIX datagram sockets, waited on by descriptor. */
internal actual fun udpEngine(factory: BufferFactory): DatagramEngine = PosixDatagramEngine(factory)
