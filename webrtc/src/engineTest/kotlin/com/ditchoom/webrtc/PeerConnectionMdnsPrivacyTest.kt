@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IpFamily
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.ice.MdnsDoubt
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.ice.MdnsResolution
import com.ditchoom.webrtc.ice.MdnsResolver
import com.ditchoom.webrtc.ice.NAME_CHECK_TIME
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.stun.IpAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * mDNS candidate privacy at the session layer (issue #88, RFC 8828): a session configured with
 * [MdnsAdvertisePolicy.Advertise] publishes `<uuid>.local` names instead of its host addresses, answers the
 * peer's queries for them, and still establishes.
 *
 * The privacy claim is asserted **against the bytes that leave** — the candidate lines this session hands
 * its application to signal — because that is the only place the property is real. Establishing is not the
 * assertion and could never be: on one flat segment RFC 8445 §7.3.1.3 peer-reflexive learning finds the path
 * from our own checks whether or not a single name was ever resolved, which is exactly the trap recorded
 * against the `mdns-*` interop lanes. So what is asserted is that the peer **resolved our name to our
 * address**, and that the address appears nowhere on the wire.
 *
 * Both halves are the production classes over the virtual network; only the group end — bind
 * 5353, join the group — is substituted.
 */
class PeerConnectionMdnsPrivacyTest {
    private val timeout = 60.seconds
    private val epoch = Instant.fromEpochSeconds(0)

    /**
     * [withMulticastMdns] wires **both** halves from one endpoint (webrtc#100).
     *
     * The two failure modes it removes are silent, which is why they are worth a fixture: advertising
     * without resolving drops every `.local` candidate the peer sends, and using a *second* endpoint for
     * the resolver mints a second set of names on a second socket — telling an observer the two belong to
     * one host, which is the leak the names exist to close.
     */
    @Test
    fun with_multicast_mdns_wires_the_resolver_and_the_advertiser_from_one_endpoint() =
        runTest {
            val endpoint = MdnsEndpoint(backgroundScope, testNet())

            val config = PeerConnectionConfig.Default.withMulticastMdns(endpoint)

            assertSame(endpoint, config.mdnsResolver, "the resolver must be the endpoint itself")
            val advertise = assertIs<MdnsAdvertisePolicy.Advertise>(config.mdnsAdvertising)
            assertSame(
                endpoint,
                advertise.advertiser,
                "the advertiser must be the SAME object as the resolver — two endpoints means two sockets " +
                    "and two sets of minted names, which is the correlation the names exist to prevent",
            )
        }

    @Test
    fun an_advertising_session_publishes_a_name_its_peer_resolves_and_never_its_address() =
        runTest {
            val f = peers(advertise = true)
            f.negotiate()

            val line = assertNotNull(withTimeoutOrNull(timeout) { f.alice.candidateLines.first() }, "alice signaled a candidate")
            assertTrue(".local " in line, "the host candidate publishes a name, not an address: $line")
            assertTrue(ALICE_IP !in line, "and the private address is nowhere on the line — not even in the foundation: $line")

            // The name is worth nothing unless the peer can turn it back into an address. That is the
            // property this whole feature exists for, and it is asserted from BOB's side, over the wire.
            f.bob.addIceCandidate(line)
            val resolved = assertNotNull(withTimeoutOrNull(timeout) { f.bobResolutions.await() }, "bob resolved alice's name")
            assertEquals(ALICE_IP, resolved.toString(), "…to alice's real address")

            assertNotNull(withTimeoutOrNull(timeout) { f.awaitConnected() }, "and the session still establishes")
        }

    @Test
    fun with_advertising_disabled_the_same_session_publishes_the_address() =
        runTest {
            // The causality proof: identical script, one config value different. Without it the assertion
            // above could be satisfied by a session that simply never gathered a host candidate.
            val f = peers(advertise = false)
            f.negotiate()

            val line = assertNotNull(withTimeoutOrNull(timeout) { f.alice.candidateLines.first() })
            assertTrue("$ALICE_IP " in line, "the default publishes the host address exactly as it always did: $line")
            assertTrue(".local" !in line, "and mints no name: $line")
        }

    @Test
    fun a_host_address_that_can_get_no_name_is_left_out_and_reported_and_never_published() =
        runTest {
            val f = peers(advertise = true, groupAvailable = false)
            val signalled = mutableListOf<String>()
            backgroundScope.launch { f.alice.candidateLines.collect { signalled += it } }
            f.negotiate()

            val missing =
                assertNotNull(
                    withTimeoutOrNull(timeout) {
                        f.alice.diagnostics
                            .filterIsInstance<SessionDiagnostic.CandidateUnavailable>()
                            .first()
                    },
                    "alice says which candidate is missing",
                )
            val notice = assertIs<IceGatheringNotice.HostNameUnavailable>(missing.notice)
            assertEquals(addressOf(ALICE_IP, ALICE_PORT), notice.address)
            assertEquals(MdnsDeclineReason.GroupUnavailable, notice.why)
            assertNotNull(withTimeoutOrNull(timeout) { f.awaitConnected() }, "her own checks still find the way")
            assertEquals(emptyList(), signalled, "and nothing with her address was signalled")
        }

    /** "No pair worked" would send the reader looking at the network. */
    @Test
    fun a_session_that_could_tell_no_address_fails_with_that_as_its_reason() =
        runTest {
            val f = peers(advertise = true, groupAvailable = false)
            val offer = f.alice.setLocalDescription() // and nobody ever answers from an address she knows
            f.alice.setRemoteDescription(answerTo(offer))
            val failed = f.alice.connectionState.first { it is PeerConnectionState.Lost } as PeerConnectionState.Lost
            val reason = assertIs<PeerConnectionFailureReason.HostAddressesWithheld>(failed.why)
            assertEquals<WithheldReason>(WithheldReason.NoNames(MdnsDeclineReason.GroupUnavailable), reason.why)
            assertTrue("HostNames.ResolvedOnly" in reason.description, reason.description)
            assertIs<WebRtcErrorKind.Network>(assertFailsWith<WebRtcException> { f.alice.awaitConnected() }.kind)
            f.alice.restartIce() // a failure of the network, so there is a way back
        }

    /** The peer got names, and nobody on its side could make anything of them. "No candidate pairs" would say nothing of that. */
    @Test
    fun a_session_that_told_only_names_and_was_not_found_says_that() =
        runTest {
            val f = peers(advertise = true)
            f.alice.setRemoteDescription(answerTo(f.alice.setLocalDescription()))
            val lost = f.alice.connectionState.first { it is PeerConnectionState.Lost } as PeerConnectionState.Lost
            assertEquals<WithheldReason>(
                WithheldReason.OnlyNames,
                assertIs<PeerConnectionFailureReason.HostAddressesWithheld>(lost.why).why,
            )
        }

    @Test
    fun a_session_whose_addresses_were_told_fails_with_the_reason_of_ice() =
        runTest {
            val f = peers(advertise = false)
            f.alice.setRemoteDescription(answerTo(f.alice.setLocalDescription()))
            val failed = f.alice.connectionState.first { it is PeerConnectionState.Lost } as PeerConnectionState.Lost
            assertIs<PeerConnectionFailureReason.Ice>(failed.why)
        }

    /** The answer of a peer on another net, which nothing reaches. */
    private suspend fun TestScope.answerTo(offer: Description): Description {
        val far = NativePeerConnection(backgroundScope, testNet(), hostAt(BOB_IP, BOB_PORT))
        far.setRemoteDescription(offer)
        return far.setLocalDescriptionWithCandidates().description
    }

    @Test
    fun names_nobody_can_ask_for_are_reported_after_the_candidate_went_out_and_the_address_is_never_told() =
        runTest {
            val f = peers(advertise = true, groupCarries = false)
            val signalled = mutableListOf<Pair<Long, String>>()
            backgroundScope.launch { f.alice.candidateLines.collect { signalled += currentTime to it } }
            f.negotiate()

            val doubtful =
                assertNotNull(
                    withTimeoutOrNull(timeout) {
                        f.alice.diagnostics
                            .filterIsInstance<SessionDiagnostic.HostNameDoubtful>()
                            .first()
                    },
                    "alice says that her name is of no use",
                )
            assertEquals(NAME_CHECK_TIME.inWholeMilliseconds, currentTime)
            assertEquals(MdnsDoubt.NoMulticast, doubtful.doubt)
            assertEquals(addressOf(ALICE_IP, ALICE_PORT), doubtful.address)
            val (at, line) = signalled.single()
            assertEquals(0, at, "the candidate waited for nothing")
            assertTrue(doubtful.name.value in line && ALICE_IP !in line, line)
        }

    @Test
    fun names_that_work_are_not_reported() =
        runTest {
            val f = peers(advertise = true)
            val seen = mutableListOf<SessionDiagnostic>()
            backgroundScope.launch { f.alice.diagnostics.collect { seen += it } }
            f.negotiate()
            delay(NAME_CHECK_TIME * 2)
            assertEquals(emptyList(), seen.filterIsInstance<SessionDiagnostic.HostNameDoubtful>())
        }

    // ---- fixture plumbing ---------------------------------------------------------------------------

    private class Peers(
        val alice: NativePeerConnection,
        val bob: NativePeerConnection,
        val bobResolutions: Resolutions,
    ) {
        /** Run the offer/answer round — which is what starts gathering, and so what produces a candidate line. */
        suspend fun negotiate() {
            val offer = alice.createOffer().sdp
            alice.setLocalDescription(SdpType.Offer, offer)
            bob.setRemoteDescription(SdpType.Offer, offer)
            val answer = bob.createAnswer().sdp
            bob.setLocalDescription(SdpType.Answer, answer)
            alice.setRemoteDescription(SdpType.Answer, answer)
        }

        suspend fun awaitConnected(): PeerConnectionState =
            alice.connectionState.first {
                when (it) {
                    is PeerConnectionState.Connected -> true
                    is PeerConnectionState.Failed -> error("expected a connection, but PeerConnection failed: ${it.why}")
                    else -> false
                }
            }
    }

    /** Records what the peer's resolver actually resolved — the `WEBRTC_REQUIRE_MDNS` discipline, in a fixture. */
    private class Resolutions(
        private val delegate: MdnsResolver,
    ) : MdnsResolver {
        private val resolved = kotlinx.coroutines.CompletableDeferred<IpAddress>()

        override suspend fun resolve(hostname: String): MdnsResolution =
            delegate.resolve(hostname).also { if (it is MdnsResolution.Resolved) resolved.complete(it.address) }

        suspend fun await(): IpAddress = resolved.await()
    }

    private fun TestScope.peers(
        advertise: Boolean,
        groupAvailable: Boolean = true,
        groupCarries: Boolean = true,
    ): Peers {
        val net = testNet()
        net.refusesGroups = { it == addressOf(ALICE_IP, 0).ip && !groupAvailable }
        net.swallowsGroups = { !groupCarries }
        val scope: CoroutineScope = backgroundScope

        val aliceMdns = endpoint(scope, net, ALICE_IP)
        val bobMdns = endpoint(scope, net, BOB_IP)
        val bobResolutions = Resolutions(bobMdns)

        val alice =
            NativePeerConnection(
                scope = scope,
                network = net,
                gathering = hostAt(ALICE_IP, ALICE_PORT),
                config =
                    PeerConnectionConfig.Default.withMdnsAdvertising(
                        if (advertise) MdnsAdvertisePolicy.Advertise(aliceMdns) else MdnsAdvertisePolicy.Disabled,
                    ),
            )
        val bob =
            NativePeerConnection(
                scope = scope,
                network = net,
                gathering = hostAt(BOB_IP, BOB_PORT),
                config = PeerConnectionConfig.Default.withMdnsResolver(bobResolutions),
            )
        // Bob's candidates flow to alice unconditionally; alice's are fed to bob by each test, because the
        // line alice publishes IS what those tests are about.
        scope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it) } }
        return Peers(alice, bob, bobResolutions)
    }

    private fun endpoint(
        scope: CoroutineScope,
        net: VirtualIceNetwork,
        ip: String,
    ): MdnsEndpoint = MdnsEndpoint(scope, net.hostAt(addressOf(ip, 0).ip), listOf(IpFamily.V4))

    private companion object {
        const val ALICE_IP = "10.0.0.1"
        const val BOB_IP = "10.0.0.2"
        const val ALICE_PORT = 4000
        const val BOB_PORT = 5000
    }
}
