package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.datagram.LinkGroupReach
import com.ditchoom.webrtc.ice.IpFamily
import com.ditchoom.webrtc.ice.MdnsAdvertisement
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.ice.MdnsDoubt
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.ice.MdnsNameCheck
import com.ditchoom.webrtc.ice.MdnsResolution
import com.ditchoom.webrtc.ice.MdnsUnresolvedReason
import com.ditchoom.webrtc.stun.IpAddress
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds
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

    /** The name does not say which kind of address it has, so waiting out one group before asking the other would cost every such name seconds. */
    @Test
    fun aNameOfTheSecondFamilyIsAnsweredAsSoonAsOneOfTheFirst() =
        runTest {
            val network = network()
            val sixOfAlice = IpAddress.V6(0x2001_0DB8_0000_0000uL, 1uL)
            val sixOfBob = IpAddress.V6(0x2001_0DB8_0000_0000uL, 2uL)
            val a = MdnsEndpoint(backgroundScope, network.hostAt(alice, sixOfAlice), IpFamily.entries, factory)
            val b = MdnsEndpoint(backgroundScope, network.hostAt(bob, sixOfBob), IpFamily.entries, factory)
            val name = assertIs<MdnsAdvertisement.Advertised>(a.advertise(sixOfAlice)).name
            assertEquals(MdnsResolution.Resolved(sixOfAlice), b.resolve(name.value))
            assertEquals(0, currentTime)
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

    private suspend fun MdnsEndpoint.checkOf(ip: IpAddress) = check(assertIs<MdnsAdvertisement.Advertised>(advertise(ip)).name)

    @Test
    fun aNameWhoseQuestionComesBackIsAnsweredAtOnce() =
        runTest {
            assertEquals(MdnsNameCheck.Answered, endpoint(network(), alice).checkOf(alice))
            assertEquals(0, currentTime)
        }

    @Test
    fun aGroupThatSwallowsWhatIsSentIsFoundOutWhenTheTimeIsUpAndWithTheReasonThePlatformGives() =
        runTest {
            val network = network()
            network.swallowsGroups = { true }
            val doubts =
                listOf(alice to LinkGroupReach.Ready, bob to LinkGroupReach.NeedsEntitlement).map { (host, needs) ->
                    network.groupsNeed = needs
                    assertIs<MdnsNameCheck.Doubtful>(endpoint(network, host).checkOf(host)).doubt
                }
            assertEquals(listOf(MdnsDoubt.NoMulticast, MdnsDoubt.AppleMulticastEntitlement), doubts)
            assertEquals(4_000, currentTime, "two checks of two seconds")
        }

    @Test
    fun anAnswerThatComesBackLateCountsUntilTheTimeIsUpAndNotAfter() =
        runTest {
            val network = network()
            network.net.latencyNanos = 999.milliseconds.inWholeNanoseconds // there and back: 1998 ms
            assertEquals(MdnsNameCheck.Answered, endpoint(network, alice).checkOf(alice))
            assertEquals(1_998, currentTime)
            network.net.latencyNanos = 1_001.milliseconds.inWholeNanoseconds
            assertEquals(MdnsDoubt.NoMulticast, assertIs<MdnsNameCheck.Doubtful>(endpoint(network, bob).checkOf(bob)).doubt)
            assertEquals(3_998, currentTime)
        }

    /** The system hands a host its own multicast before the Wi-Fi driver drops everybody else's, so its own answer proves nothing. */
    @Test
    fun whereALockMayBeMissingOnlyAnotherHostProvesThatNamesAreHeard() =
        runTest {
            val network = network()
            network.groupsNeed = LinkGroupReach.NeedsMulticastLock
            val a = endpoint(network, alice)
            assertEquals(MdnsDoubt.NoMulticastLockOrNoNeighbour, assertIs<MdnsNameCheck.Doubtful>(a.checkOf(alice)).doubt)
            assertEquals(2_000, currentTime)

            val again = async { a.checkOf(alice) }
            delay(500)
            endpoint(network, bob).advertise(bob)
            val asked = async { endpoint(network, IpAddress.V4(0x0A000003u)).resolve("somebody.local") }
            assertEquals(MdnsNameCheck.Answered, again.await(), "any word of another host will do")
            assertEquals(2_500, currentTime)
            assertEquals(MdnsNameCheck.Answered, a.checkOf(alice))
            assertEquals(2_500, currentTime, "and it is remembered")
            asked.await()
        }

    @Test
    fun aNameThatIsGoneBeforeTheTimeIsUpIsNotWarnedOf() =
        runTest {
            val network = network()
            network.swallowsGroups = { true }
            val a = endpoint(network, alice)
            val name = assertIs<MdnsAdvertisement.Advertised>(a.advertise(alice)).name
            val check = async { a.check(name) }
            delay(500)
            a.withdraw(name)
            assertEquals(MdnsNameCheck.NotChecked, check.await())
            val closed = async { a.checkOf(alice) }
            delay(500)
            a.close()
            assertEquals(MdnsNameCheck.NotChecked, closed.await())
        }
}
