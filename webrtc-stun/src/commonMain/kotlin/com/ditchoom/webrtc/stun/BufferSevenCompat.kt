package com.ditchoom.webrtc.stun

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes

// Trial port (buffer 6 -> 7): buffer 7 sizes are ByteCount; webrtc-stun spells sizes as Int everywhere.
internal fun BufferFactory.allocate(
    size: Int,
    byteOrder: ByteOrder,
): PlatformBuffer = allocate(size.bytes, byteOrder)

internal fun BufferFactory.allocate(size: Int): PlatformBuffer = allocate(size.bytes)
