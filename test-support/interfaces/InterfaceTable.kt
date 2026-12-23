package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.IpAddress
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** That [snapshot] is this machine's interface table. Loopback is in it: an end may stand on it, and it never goes away. */
internal fun assertRealInterfaceTable(snapshot: InterfaceSnapshot) {
    val interfaces = assertIs<InterfaceSnapshot.Enumerated>(snapshot, "$snapshot").interfaces
    val loopback = setOf<IpAddress>(IpAddress.V4(0x7F000001u), IpAddress.V6(0uL, 1uL))
    assertTrue(interfaces.any { it.address.ip in loopback }, "$interfaces")
    assertTrue(interfaces.all { it.networkId.value.isNotEmpty() && it.address.port.toInt() == 0 }, "$interfaces")
}
