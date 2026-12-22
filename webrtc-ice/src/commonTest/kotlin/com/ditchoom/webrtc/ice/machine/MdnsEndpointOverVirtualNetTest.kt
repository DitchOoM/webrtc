package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.IpFamily
import com.ditchoom.webrtc.ice.MdnsAdvertisement
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.ice.MdnsResolution
import com.ditchoom.webrtc.ice.MdnsUnresolvedReason
import com.ditchoom.webrtc.stun.IpAddress
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.seconds

class MdnsEndpointOverVirtualNetTest {
    private val factory = BufferFactory.Default
    private val alice = IpAddress.V4(0x0A000001u)
    private val bob = IpAddress.V4(0x0A000002u)

    private fun TestScope.network() = VirtualIceNetwork(factory) { currentTime * 1_000_000 }

    private fun TestScope.endpoint(
        network: VirtualIceNetwork,
        ip: IpAddress,
    ) = MdnsEndpoint(backgroundScope, network.hostAt(ip), listOf(IpFamily.V4), factory, 2.seconds)

    @Test
    fun oneHostResolvesTheNameAnotherGaveItsAddress() =
        runTest {
            val network = network()
            val a = endpoint(network, alice)
            val b = endpoint(network, bob)
            val name = assertIs<MdnsAdvertisement.Advertised>(a.advertise(alice)).name
            assertEquals(MdnsResolution.Resolved(alice), b.resolve(name.value))
            assertEquals(0, currentTime, "answered, not timed out")
            assertEquals(name, assertIs<MdnsAdvertisement.Advertised>(a.advertise(alice)).name, "one address keeps one name")
        }

    @Test
    fun severalQuestionsAtOnceEachGetTheirOwnAnswer() =
        runTest {
            val network = network()
            val a = endpoint(network, alice)
            val b = endpoint(network, bob)
            val second = IpAddress.V4(0x0A000009u)
            val one = assertIs<MdnsAdvertisement.Advertised>(a.advertise(alice)).name
            val two = assertIs<MdnsAdvertisement.Advertised>(a.advertise(second)).name
            assertNotEquals(one, two)
            val answers = listOf(async { b.resolve(one.value) }, async { b.resolve(two.value) }).map { it.await() }
            assertEquals(listOf<MdnsResolution>(MdnsResolution.Resolved(alice), MdnsResolution.Resolved(second)), answers)
        }

    @Test
    fun aNameNobodyAnswersForAndAWithdrawnNameResolveToNothingWhenTheBudgetIsSpent() =
        runTest {
            val network = network()
            val a = endpoint(network, alice)
            val b = endpoint(network, bob)
            val name = assertIs<MdnsAdvertisement.Advertised>(a.advertise(alice)).name
            a.withdraw(name)
            assertEquals(MdnsResolution.Unresolved(MdnsUnresolvedReason.NoAnswer), b.resolve(name.value))
            assertEquals(2_000, currentTime)
        }

    @Test
    fun aHostThatCannotJoinTheGroupDeclinesAndAsksAgainNextTime() =
        runTest {
            val network = network()
            network.refusesGroups = { it == alice }
            val a = endpoint(network, alice)
            assertEquals(MdnsDeclineReason.GroupUnavailable, assertIs<MdnsAdvertisement.Declined>(a.advertise(alice)).reason)
            assertEquals(MdnsResolution.Unresolved(MdnsUnresolvedReason.GroupUnavailable), a.resolve("x.local"))
            assertEquals(MdnsResolution.Unresolved(MdnsUnresolvedReason.NotALocalName), a.resolve("example.org"))
            network.refusesGroups = { false }
            assertIs<MdnsAdvertisement.Advertised>(a.advertise(alice))
        }

    @Test
    fun aClosedEndpointDeclinesAndResolvesNothing() =
        runTest {
            val a = endpoint(network(), alice)
            a.close()
            assertEquals(MdnsDeclineReason.NoResponder, assertIs<MdnsAdvertisement.Declined>(a.advertise(alice)).reason)
            assertEquals(MdnsResolution.Unresolved(MdnsUnresolvedReason.ResolverClosed), a.resolve("x.local"))
        }
}
