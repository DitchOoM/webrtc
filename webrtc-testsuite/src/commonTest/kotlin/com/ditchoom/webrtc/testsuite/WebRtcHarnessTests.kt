@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc.testsuite

import com.ditchoom.webrtc.ice.CandidateType
import com.ditchoom.webrtc.testsuite.harness.NatType
import com.ditchoom.webrtc.testsuite.harness.NetworkImpairment
import com.ditchoom.webrtc.testsuite.harness.WebRtcHarnessScope
import com.ditchoom.webrtc.testsuite.harness.withWebRtcHarness
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime

/**
 * W7 Phase 3 validation of the published `withWebRtcHarness { }` consumer harness — the mirror of
 * socket's `NetworkHarnessTests`, but driving the deterministic in-memory **vnet** under `runTest`
 * virtual time (not real docker; that is the L2/L3 `test-harness/` concern). Every test asserts
 * **observable establishment state** (Connected + a data-channel echo, or a typed failure) under the
 * harness's virtual `establishTimeout` **watchdog** — never a wall-clock budget (directive #4). The
 * whole matrix replays at zero wall-clock on every platform the module builds (Apple is
 * compile-faithful here; JVM/Linux runtime-validated).
 */
class WebRtcHarnessTests {
    /** A flat (no-NAT) link establishes and echoes a data-channel message on the host candidate pair. */
    @Test
    fun flatLinkEstablishesAndRoundTrips() =
        runTest {
            scenario {
                natType(NatType.None)
                val echoed = roundTrip("ping")
                assertEquals("ping", echoed, "flat link should echo the data-channel payload")
                assertEquals(CandidateType.Host, establish().selectedPair?.local?.type, "flat link selects a host pair")
            }
        }

    /**
     * A full-cone NAT on both peers connects through the NATs' external addresses, not through the relay.
     *
     * FINDING (differs from the suite on the old stack, which pinned a server-reflexive remote candidate): the remote half of the
     * selected pair is peer-reflexive, at the answerer's NAT address. On the virtual clock the answerer's first check reaches the
     * offerer before the answerer's server-reflexive candidate has been signalled, so the offerer learns the address from the check
     * (RFC 8445 section 7.3.1.3) and keeps that type when the same address is signalled a moment later. The pair is still the
     * direct one: the local half is the host base (RFC 8445 section 6.1.2.2) and nothing is relayed.
     */
    @Test
    fun fullConeNatConnectsThroughTheExternalAddresses() =
        runTest {
            scenario {
                natType(NatType.FullCone)
                assertEquals("hello", roundTrip("hello"))
                val pair = assertNotNull(establish().selectedPair, "full-cone should select a candidate pair")
                assertEquals(CandidateType.Host, pair.local.type, "a local server-reflexive candidate pairs as its base (RFC 8445 6.1.2.2)")
                assertEquals(CandidateType.PeerReflexive, pair.remote.type)
                assertEquals(
                    "203.0.113.20",
                    pair.remote.address.ip
                        .toString(),
                    "the answerer's NAT address, not the relay's",
                )
            }
        }

    /**
     * A symmetric NAT defeats server-reflexive addresses, so the peers meet on a TURN relay.
     *
     * FINDING (differs from the suite on the old stack, which pinned a relayed LOCAL candidate): the selected pair is the offerer's
     * host end to the answerer's relayed address. Its priority is higher than that of the relay to relay pair (RFC 8445 section 6.1.2.3:
     * the lower candidate priority is the same, the higher is a host's), the answerer's relay accepts the offerer's NAT address
     * through the permission it installed, and so the offerer never needs a relay of its own.
     */
    @Test
    fun symmetricNatMeetsOnTheAnswerersRelay() =
        runTest {
            scenario {
                natType(NatType.Symmetric)
                assertEquals("relayed", roundTrip("relayed"))
                val pair = assertNotNull(establish().selectedPair)
                assertEquals(CandidateType.Host, pair.local.type)
                assertEquals(CandidateType.Relayed, pair.remote.type, "symmetric to symmetric can only meet through a relay")
                assertEquals(
                    establish().manifest.turn.ip,
                    pair.remote.address.ip
                        .toString(),
                    "the relay is the TURN server's",
                )
            }
        }

    /** `relayOnly()` offers only relay candidates, so the relay path is used even under a lenient NAT. */
    @Test
    fun relayOnlyForcesTheRelayPath() =
        runTest {
            scenario {
                natType(NatType.PortRestrictedCone)
                relayOnly()
                val conn = establish()
                assertEquals(CandidateType.Relayed, conn.selectedPair?.local?.type, "relayOnly must select a relay pair")
                assertEquals(CandidateType.Relayed, conn.selectedPair?.remote?.type, "relayOnly peers are both relayed")
                assertTrue(conn.manifest.relayOnly, "manifest records the relay-only policy")
            }
        }

    /** An impaired link (loss + jittered delay) still establishes deterministically under virtual time. */
    @Test
    fun impairedLinkStillEstablishes() =
        runTest {
            scenario {
                impaired(loss = 0.1, delay = 20.milliseconds, jitter = 5.milliseconds)
                assertEquals("through-loss", roundTrip("through-loss"), "retransmission carries the payload over a lossy link")
            }
        }

    /** The resolved manifest reflects exactly the requested scenario (what was asked was provisioned). */
    @Test
    fun manifestReflectsTheRequestedScenario() =
        runTest {
            scenario {
                natType(NatType.Symmetric)
                val impairment = NetworkImpairment.of(delay = 10.milliseconds, loss = 0.02)
                impaired(impairment)
                val manifest = establish().manifest
                assertEquals(NatType.Symmetric, manifest.natType)
                assertEquals(false, manifest.relayOnly)
                assertEquals(impairment, manifest.impairment)
                assertEquals(3478, manifest.stun.port, "STUN endpoint is described")
                assertEquals(3478, manifest.turn.port, "TURN endpoint is described")
                assertTrue(manifest.offerer.ip != manifest.answerer.ip, "the two peers have distinct host IPs")
            }
        }

    /** Reconfiguring a live scenario is a modeled illegal state — a guarded check, not silent drift. */
    @Test
    fun configuringAfterEstablishThrows() =
        runTest {
            scenario {
                establish()
                assertFailsWith<IllegalStateException> { natType(NatType.Symmetric) }
                assertFailsWith<IllegalStateException> { relayOnly() }
            }
        }

    /** The counting (tracking) buffer factory observes real allocations — the no-runaway-alloc invariant. */
    @Test
    fun allocationsAreTracked() =
        runTest {
            scenario {
                assertEquals(0L, allocationCount, "no allocations before establishment")
                roundTrip("count-me")
                assertTrue(allocationCount > 0L, "the vnet + peers allocated buffers through the tracked factory")
            }
        }

    /**
     * **The invariant a consumer could not assert until now** (TESTING.md §4.1, directive #6): every
     * buffer the scenario allocated came back. Run over the relay path deliberately — it is the longest
     * one, so the census covers the vnet's delivery copies, both peers' ICE/SCTP, the TURN server's
     * control and relay loops, and the harness's own echo responder in a single number.
     */
    @Test
    fun aFinishedScenarioReturnsEveryBuffer() =
        runTest {
            scenario {
                natType(NatType.Symmetric)
                relayOnly()
                assertEquals("drain-me", roundTrip("drain-me"))
                assertNoBufferLeaks("the relay-only symmetric-NAT scenario")
            }
        }

    /** The same, over the impaired fabric — a delayed/duplicated datagram is owned by its own coroutine. */
    @Test
    fun anImpairedScenarioReturnsEveryBuffer() =
        runTest {
            scenario {
                impaired(loss = 0.1, delay = 20.milliseconds, jitter = 5.milliseconds, duplicate = 0.1)
                assertEquals("lossy", roundTrip("lossy"))
                assertNoBufferLeaks("the impaired scenario")
            }
        }

    /**
     * The census is a value, not just an assertion — and it is trustworthy or it says so. A saturated
     * pool would make `outstandingChunks` under-report, so a consumer reading the numbers can tell a
     * clean run from an unmeasurable one without knowing how a pool behaves at its cap.
     */
    @Test
    fun theCensusReportsWhatItMeasured() =
        runTest {
            scenario {
                roundTrip("census")
                val census = bufferCensus()
                assertTrue(census.allocations > 0, "the scenario allocated through the tracked factory")
                assertTrue(census.chunksCreated > 0, "the pool created chunks — a vacuous census proves nothing")
                assertEquals(false, census.saturated, "the harness pool must not fill, or the measurement is worthless: $census")
                assertEquals(0, census.outstandingChunks, "every chunk back in the pool: $census")
                assertEquals(0, census.unreleasedBuffers, "every buffer released: $census")
                assertTrue(census.isDrained, "isDrained is the conjunction of the three above: $census")
            }
        }

    /** [WebRtcHarnessScope.close] is idempotent and leaves the scenario unusable rather than half-alive. */
    @Test
    fun closeIsIdempotentAndFinal() =
        runTest {
            scenario {
                establish()
                close()
                close()
                assertFailsWith<IllegalStateException> { establish() }
            }
        }

    /** `establish()` is idempotent: repeated calls return the same live connection, not a fresh one. */
    @Test
    fun establishIsIdempotent() =
        runTest {
            scenario {
                val first = establish()
                val second = establish()
                assertTrue(first === second, "establish() must be idempotent")
            }
        }

    /**
     * A flat link connects on the host ends of the two peers, and nothing is relayed.
     *
     * FINDING (differs from the suite on the old stack, which pinned a host remote candidate): the remote half is peer-reflexive at
     * the answerer's host address, for the reason given at the full-cone case: the answerer's first check reaches the offerer before
     * its host candidate has been signalled. The address is the answerer's host end all the same.
     */
    @Test
    fun flatLinkConnectsOnTheHostEnds() =
        runTest {
            scenario {
                natType(NatType.None)
                val conn = establish()
                assertNull(conn.manifest.impairment, "clean link by default")
                val pair = assertNotNull(conn.selectedPair)
                assertEquals(CandidateType.Host, pair.local.type)
                assertEquals(CandidateType.PeerReflexive, pair.remote.type)
                assertEquals(
                    conn.manifest.answerer.ip,
                    pair.remote.address.ip
                        .toString(),
                )
                assertEquals(
                    conn.manifest.answerer.port,
                    pair.remote.address.port
                        .toInt(),
                )
            }
        }

    /**
     * Every scenario of this suite runs with its buffers counted out and in: whatever the block does, the two sessions must have
     * given back every buffer they took when it ends. A block that allocated nothing fails too, since it proved nothing.
     */
    private suspend fun TestScope.scenario(block: suspend WebRtcHarnessScope.() -> Unit) =
        withWebRtcHarness(scope = backgroundScope) {
            block()
            assertNoBufferLeaks("the scenario")
        }
}
