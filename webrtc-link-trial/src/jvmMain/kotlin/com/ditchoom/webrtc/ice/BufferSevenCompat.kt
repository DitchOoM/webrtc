package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes

// Trial port: buffer 7 sizes are ByteCount. The old default (networkBuffer(): "native if Default is native, else
// deterministic") exists because buffer 6 sockets needed native memory; with SendRecords' one memory block the
// link owns that requirement, so the core's default is simply the injected factory.
internal fun networkBuffer(): BufferFactory = BufferFactory.Default

internal fun BufferFactory.allocate(
    size: Int,
    byteOrder: ByteOrder,
): PlatformBuffer = allocate(size.bytes, byteOrder)

internal fun BufferFactory.allocate(size: Int): PlatformBuffer = allocate(size.bytes)
