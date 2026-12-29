@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.network.AddressUse
import com.ditchoom.webrtc.stun.IpAddress
import org.junit.Assume.assumeTrue
import java.net.Inet4Address
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Whose an address is, when two networks are there already. Not on a device with one. Socket's monitor knows the default network at once and is told of
 * the others by callback, milliseconds later: the first session of a [UdpIceNetwork] can open its socket on the other network before that.
 */
class NetworksOfAPhoneTest {
    private val manager =
        InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Test
    fun theNetworkBesideTheDefaultIsFound() {
        val there = CompletableFuture<Network>()
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    there.complete(network)
                }

                override fun onUnavailable() {
                    there.cancel(false)
                }
            }
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        manager.requestNetwork(request, callback, 20_000)
        try {
            val mobile = runCatching { there.get(30, TimeUnit.SECONDS) }.getOrNull()
            assumeTrue("there is no mobile network", mobile != null)
            checkNotNull(mobile)
            assumeTrue("mobile is the default", manager.activeNetwork != mobile)
            Thread.sleep(500)
            val address =
                checkNotNull(manager.getLinkProperties(mobile))
                    .linkAddresses
                    .map { it.address }
                    .filterIsInstance<Inet4Address>()
                    .first()
                    .address
                    .fold(0u) { all, byte -> (all shl 8) or byte.toUByte().toUInt() }
            val wanted: NetworkBinding = handle(mobile.networkHandle)
            repeat(20) {
                val networks = HostAddresses.ofTheSystem()
                val begins = System.nanoTime()
                while ((networks.at(IpAddress.V4(address)) as? AddressUse.With)?.binding != wanted &&
                    System.nanoTime() - begins < 5_000_000_000
                ) {
                    Thread.yield()
                }
                Log.i("two-networks", "known after ${(System.nanoTime() - begins) / 1_000} us")
                assertEquals(wanted, (networks.at(IpAddress.V4(address)) as? AddressUse.With)?.binding)
                networks.close()
            }
        } finally {
            manager.unregisterNetworkCallback(callback)
        }
    }
}
