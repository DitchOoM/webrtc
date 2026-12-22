@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.webrtc.stun.IpAddress
import com.sun.management.UnixOperatingSystemMXBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The descriptors of the process, as the system counts them: the names' endpoint keeps none of its sockets, selectors and pipes. */
class MdnsDescriptorsJvmTest {
    private fun openDescriptors(): Long? =
        (ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean)?.openFileDescriptorCount

    /** Nothing said here leaves this host. */
    private val loopback =
        InterfaceEnumerator {
            val all = assertIs<InterfaceSnapshot.Enumerated>(systemInterfaceEnumerator().enumerate()).interfaces
            val id = all.first { it.address.ip.isLoopback }.networkId
            InterfaceSnapshot.Enumerated(all.filter { it.networkId == id })
        }

    private suspend fun useOnce(): Long =
        withTimeout(30.seconds) {
            val factory = BufferFactory.Default
            val network = UdpIceNetwork(lazyOf(udpEngine(factory)), ::openLinkPoller, blockingThreads, TimeSource.Monotonic, loopback)
            val endpoint = MdnsEndpoint(this, network, listOf(IpFamily.V4), factory)
            assertIs<MdnsAdvertisement.Advertised>(endpoint.advertise(IpAddress.V4(0x0A000001u)))
            val inUse = checkNotNull(openDescriptors())
            endpoint.close()
            inUse
        }

    @Test
    fun usingAnEndpointManyTimesLeavesNoDescriptorBehind() {
        if (openDescriptors() == null) return // Windows does not count them
        runBlocking(Dispatchers.Default) {
            useOnce() // what is loaded once stays
            val before = checkNotNull(openDescriptors())
            var inUse = 0L
            repeat(TIMES) { inUse = useOnce() }
            val after = checkNotNull(openDescriptors())
            assertTrue(inUse > before, "an endpoint in use has some: $before before, $inUse in use")
            assertTrue(after < before + TIMES, "one left behind each time would be $TIMES: $before before, $after after")
        }
    }

    private companion object {
        const val TIMES = 50
    }
}
