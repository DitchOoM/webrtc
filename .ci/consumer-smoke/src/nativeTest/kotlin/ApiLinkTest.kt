package consumer.smoke

import com.ditchoom.webrtc.WebRtcSupport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The Kotlin/Native **link gate**: reaching [Smoke] pulls the published `webrtc-testsuite` klib (and its
 * transitive `:webrtc`/`:webrtc-*` klibs) into a linked K/N test binary, so a klib left out of the
 * publish surfaces as a link-time failure here rather than slipping past dependency resolution. Runs no
 * network — its purpose is to make the published surface reachable for the native linker.
 *
 * Lives in `nativeTest`, **not** `linuxX64Test`. The default hierarchy template maps it to whichever
 * native target the host declares — `linuxX64Test` on Linux, `macosArm64Test` on macOS — so both hosts'
 * klibs get link-tested. It was Linux-only once, which meant the macOS lane silently ran four tests
 * instead of six and never link-tested the Apple klibs at all.
 */
class ApiLinkTest {
    @Test
    fun publishedSurfaceLinksOnNative() {
        assertEquals(5, Smoke.natTypes().size, "the published NatType taxonomy has five variants")
    }

    /**
     * The same gate for `com.ditchoom:webrtc` itself: touching the consumer API forces its klib (and the
     * `webrtc-ice` and `webrtc-sctp` klibs behind it) into the linked binary, so a coordinate that
     * resolves on the JVM but published no native variant fails here instead of in a consumer's build.
     */
    @Test
    fun publishedConsumerApiLinksOnNative() {
        assertEquals(2, Smoke.iceServers().size)
        val scope = CoroutineScope(Job())
        assertIs<WebRtcSupport.Available>(Smoke.webRtcSupport(scope))
        scope.cancel()
    }
}
