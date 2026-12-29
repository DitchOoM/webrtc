@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.ditchoom.network.installAndroidApplicationContext
import com.ditchoom.network.installAndroidContext
import com.ditchoom.network.resetAndroidContextForTesting
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.network.AddressUse
import com.ditchoom.webrtc.stun.IpAddress
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor

/** What a socket is bound to on Android, from what `ConnectivityManager` tells of the networks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [ROBOLECTRIC_SDK])
class AndroidAddressNetworksTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val mobile = ShadowNetwork.newInstance(101)
    private val wifi = ShadowNetwork.newInstance(102)
    private val vpn = ShadowNetwork.newInstance(103)

    @Before
    fun nothingInstalled() {
        SocketNetworkMonitor.resetProcessDefaultForTesting()
        SocketNetworkMonitor.resetAndroidContextForTesting()
    }

    private fun tell(
        network: android.net.Network,
        transport: Int,
        vararg cidrs: String,
    ) {
        val capabilities =
            ShadowNetworkCapabilities.newInstance().also {
                shadowOf(it).addTransportType(transport)
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            }
        // The SDK hides the constructor and the setter.
        val addresses =
            cidrs.map {
                ReflectionHelpers.callConstructor(
                    LinkAddress::class.java,
                    ClassParameter.from(String::class.java, it),
                )
            }
        val properties = LinkProperties()
        ReflectionHelpers.callInstanceMethod<Any>(properties, "setLinkAddresses", ClassParameter.from(Collection::class.java, addresses))
        for (callback in shadowOf(manager).networkCallbacks) {
            callback.onAvailable(network)
            callback.onCapabilitiesChanged(network, capabilities)
            callback.onLinkPropertiesChanged(network, properties)
        }
    }

    /** Wi-Fi is the default from the second message on, and the address of mobile stays mobile's. */
    @Test
    fun eachAddressIsBoundToTheNetworkThatHasItWhicheverIsTheDefault() {
        SocketNetworkMonitor.installAndroidApplicationContext(context)
        val networks = HostAddresses.ofTheSystem()
        tell(mobile, NetworkCapabilities.TRANSPORT_CELLULAR, "10.1.0.5/30", "2001:db8:5::1/64")
        tell(wifi, NetworkCapabilities.TRANSPORT_WIFI, "192.0.2.7/24")

        val onMobile: NetworkPin = NetworkPin.Handle(mobile.networkHandle)
        assertEquals(onMobile, networks.pinOf(IpAddress.V4(0x0A010005u)))
        assertEquals(onMobile, networks.pinOf(checkNotNull(IpAddress.V6.parse("2001:db8:5::1"))))
        assertEquals<NetworkPin>(NetworkPin.Handle(wifi.networkHandle), networks.pinOf(IpAddress.V4(0xC0000207u)))
        assertEquals<NetworkBinding>(
            NetworkBinding.DefaultRoute,
            (networks.at(IpAddress.V4(0x7F000001u)) as AddressUse.With).binding,
            "loopback is in no network",
        )
        // The interface table would call the two addresses of mobile two networks when one of them is lent.
        val tag = networks.networkOf(IpAddress.V4(0x0A010005u), emptyList())
        assertTrue(tag is AddressNetwork.Is)
        assertEquals(tag, networks.networkOf(checkNotNull(IpAddress.V6.parse("2001:db8:5::1")), emptyList()))
        val other = networks.networkOf(IpAddress.V4(0xC0000207u), emptyList())
        assertTrue(other is AddressNetwork.Is && other != tag)
        val unlisted = IpAddress.V4(0x7F000001u)
        val table =
            listOf(
                LocalInterface(
                    NetworkId("lo"),
                    com.ditchoom.webrtc.stun
                        .TransportAddress(unlisted, 0u),
                ),
            )
        assertEquals<AddressNetwork>(
            AddressNetwork.NotKnown,
            networks.networkOf(unlisted, table),
            "the names of interfaces are no networks here",
        )
        networks.close()
        assertTrue(shadowOf(manager).networkCallbacks.isEmpty(), "it gives its callbacks back")
    }

    /** With a monitor of the application's own, which stays open: a network with IPv6 alone lends its applications an IPv4 address (RFC 7335) that Android puts in no list. */
    @Test
    fun aLentAddressIsOfTheNetworkWithoutIpv4() {
        SocketNetworkMonitor.installAndroidContext(context)
        val networks = HostAddresses.ofTheSystem()
        tell(mobile, NetworkCapabilities.TRANSPORT_CELLULAR, "2001:db8:5::1/64")
        tell(wifi, NetworkCapabilities.TRANSPORT_WIFI, "192.0.2.7/24")
        assertEquals<NetworkPin>(NetworkPin.Handle(mobile.networkHandle), networks.pinOf(IpAddress.V4(0xC0000004u)))
        networks.close()
        assertTrue(shadowOf(manager).networkCallbacks.isNotEmpty(), "the application's monitor is not ours to close")
    }

    /** Mobile is still there when a VPN takes its place as the default network, and the VPN's own address is the one that is left. */
    @Test
    fun besideAVpnItsOwnAddressIsLeft() {
        SocketNetworkMonitor.installAndroidApplicationContext(context)
        val networks = HostAddresses.ofTheSystem()
        tell(mobile, NetworkCapabilities.TRANSPORT_CELLULAR, "10.1.0.5/30")
        tell(vpn, NetworkCapabilities.TRANSPORT_VPN, "10.8.0.2/24")
        assertEquals(NetworkRefusal.BesideVpn, (networks.at(IpAddress.V4(0x0A010005u)) as AddressUse.Not).refusal())
        assertTrue(networks.at(IpAddress.V4(0x0A080002u)) is AddressUse.With)
        networks.close()
    }

    /** Nobody says which network it is, so it may be one beside a VPN. */
    @Test
    fun withoutAContextOnlyTheAddressTheSystemSendsFromIsUsed() {
        val networks = HostAddresses.ofTheSystem()
        assertTrue(networks.at(IpAddress.V4(0x0A010005u)) is AddressUse.Not)
        networks.close()
    }

    private fun HostAddresses.pinOf(address: IpAddress): NetworkPin = ((at(address) as AddressUse.With).binding as NetworkBinding.To).pin
}
