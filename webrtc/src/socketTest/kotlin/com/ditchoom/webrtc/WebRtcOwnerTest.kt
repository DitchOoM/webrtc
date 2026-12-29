package com.ditchoom.webrtc

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.InterfaceKind
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.NetworkRefusal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What an application gets from [webRtc], over this platform's own sockets, and what it has back of its memory when all is closed. The watchdog only ends a test that hangs. */
class WebRtcOwnerTest {
    private val memory = SharedMemory()

    private fun check(test: suspend (CoroutineScope) -> Unit) =
        runBlocking {
            withTimeout(60.seconds) {
                val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
                test(scope)
                memory.assertAllBack()
                scope.coroutineContext.job.cancelAndJoin()
            }
        }

    private fun make(
        scope: CoroutineScope,
        more: OwnStackConfig.Builder.() -> Unit = {},
    ): WebRtc =
        assertIs<WebRtcSupport.Available>(
            webRtc(scope) {
                ownStack {
                    hostNames = HostNames.ResolvedOnly
                    bufferFactory = memory
                    more()
                }
            },
        ).webRtc

    @Test
    fun closing_ends_every_connection_started_or_not_and_leaves_the_scope_alone() =
        check { scope ->
            val webRtc = make(scope)
            val untouched = webRtc.peerConnection()
            val offering = webRtc.peerConnection()
            offering.createDataChannel("chat")
            offering.setLocalDescription()
            webRtc.close()
            assertEquals(PeerConnectionState.Closed(Side.Here), untouched.connectionState.value)
            assertEquals(PeerConnectionState.Closed(Side.Here), offering.connectionState.value)
            assertTrue(scope.isActive)
            webRtc.close()
            assertEquals<WebRtcErrorKind>(
                WebRtcErrorKind.Closed(Side.Here),
                assertFailsWith<WebRtcException> { webRtc.peerConnection() }.kind,
            )
        }

    /** Automatic restarts are nothing without news of the network, and an application is not told that it has none. */
    @Test
    fun the_systems_network_is_watched_on_every_platform_with_sockets() {
        val stack = assertIs<OwnStack>(assertIs<Platform.Has>(platformWebRtc(WebRtcConfig.Builder().build())).webRtc)
        assertIs<WatchedNetwork.By>(stack.system())
        stack.close()
    }

    /** The machine that runs this has no mobile data, so a connection that may use nothing else says of each address that it was left out. */
    @Test
    fun the_networks_an_application_allows_are_the_ones_that_are_used() =
        check { scope ->
            val webRtc = make(scope) { networks = AllowedNetworks.only(InterfaceKind.Cellular) }
            val pc = webRtc.peerConnection()
            pc.createDataChannel("chat")
            pc.setLocalDescription()
            val left = pc.diagnostics.filterIsInstance<SessionDiagnostic.CandidateUnavailable>().first()
            assertEquals(NetworkRefusal.NetworkNotAllowed, assertIs<IceGatheringNotice.AddressUnusable>(left.notice).why)
            webRtc.close()
        }

    @Test
    fun cancelling_the_scope_ends_a_connection_that_never_began() =
        check { scope ->
            val own = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
            val webRtc = make(own)
            val pc = webRtc.peerConnection()
            own.coroutineContext.job.cancelAndJoin()
            assertEquals(PeerConnectionState.Closed(Side.Here), pc.connectionState.value)
            webRtc.close() // the scope is no owner of the memory: this waits until it is back
        }

    /** The one that is closed by itself leaves nothing behind in the owner, and the others go on. */
    @Test
    fun one_connection_ends_without_the_others() =
        check { scope ->
            val webRtc = make(scope)
            val alice = webRtc.peerConnection()
            val bob = webRtc.peerConnection()
            webRtc.peerConnection().close()
            scope.launch { for (candidate in alice.localIceCandidates) bob.addIceCandidate(candidate) }
            scope.launch { for (candidate in bob.localIceCandidates) alice.addIceCandidate(candidate) }
            val chat = alice.createDataChannel("chat")
            bob.setRemoteDescription(alice.setLocalDescription())
            alice.setRemoteDescription(bob.setLocalDescription())
            chat.send("hello")
            assertEquals("hello", bob.incomingDataChannels.receive().nextText())
            alice.close()
            assertEquals(PeerConnectionState.Closed(Side.Peer), bob.connectionState.first { it is PeerConnectionState.Closed })
            webRtc.close()
        }
}
