package com.ditchoom.webrtc

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a session leaves is seen in each test that makes one. On the virtual network, and with a browser that is played, it comes from the
 * functions of `NothingStays.kt`, each of which has it closed and counted ([sessionTest]). Over real sockets the test makes it, with a [SharedMemory] for each and
 * the question for each whether all is back. Read from the sources, so the tests of every platform are looked at, also those that only a device runs.
 */
class EverySessionIsCountedTest {
    private val makesOne = Regex("""\b(NativePeerConnection|BrowserPeerConnection|webRtcOver|webRtc)\(""")

    private val exempt =
        mapOf(
            "RealUdpTransferTest" to "it is about the default memory, which the collector gives back",
            "WebRtcOwnerTest" to "its memory is also that of the network's threads, which end after the close",
            "MainThreadSessionTest" to "the same",
            "PeerConnectionDelegationTest" to "its sessions are the browser's",
        )

    private fun String.count(what: String) = windowed(what.length).count { it == what }

    /** Nothing, or how [source] makes sessions that it does not count. */
    private fun uncounted(
        name: String,
        source: String,
    ): List<String> {
        val made = makesOne.findAll(source).count()
        val counts =
            if (name ==
                "NothingStays"
            ) {
                listOf("held.life(scope)", "held.toClose += ")
            } else {
                listOf("SharedMemory()", ".assertAllBack()")
            }
        return counts.filter { source.count(it) != made }.map { "$name makes $made and has ${source.count(it)} of $it" }
    }

    @Test
    fun noTestMakesOneThatNobodyCounts() {
        val tests =
            File("src")
                .listFiles { set -> set.name.endsWith("Test") }
                .orEmpty()
                .flatMap { set -> set.walk().filter { it.extension == "kt" && it.nameWithoutExtension != this::class.simpleName } }
        val making = tests.filter { makesOne.containsMatchIn(it.readText()) }
        assertTrue(making.size >= 5, "found only $making")
        val uncounted =
            making
                .associate { it.nameWithoutExtension to uncounted(it.nameWithoutExtension, it.readText()) }
                .filterValues { it.isNotEmpty() }
        assertEquals(emptyList(), uncounted.filterKeys { it !in exempt }.values.flatten())
        assertEquals(exempt.keys, uncounted.keys, "one that is counted needs no exemption")
    }

    @Test
    fun itSeesTheSecondOneOfAFileAndTheOneThatIsNotAskedAbout() {
        val one = "val memory = SharedMemory()\nwebRtcOver(net, scope, gathering) { ownStack { bufferFactory = memory } }\n"
        assertEquals(0, uncounted("A", one + "memory.assertAllBack()").size)
        assertEquals(2, uncounted("A", one + "webRtcOver(net, scope, gathering)\nmemory.assertAllBack()").size)
        assertEquals(1, uncounted("A", one).size)
        assertEquals(2, uncounted("A", "BrowserPeerConnection(scope, peer, 30.seconds)").size)
    }
}
