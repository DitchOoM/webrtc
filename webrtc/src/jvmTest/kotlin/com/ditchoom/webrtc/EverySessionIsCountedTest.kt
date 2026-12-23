package com.ditchoom.webrtc

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a session leaves is seen in each test that makes one: on the virtual network it comes from [session] or [webRtcIn] ([sessionTest]), and over
 * real sockets its memory is a [SharedMemory]. Read from the sources, so the tests of every platform are looked at, also those that only a device runs.
 */
class EverySessionIsCountedTest {
    private val makesOne = Regex("""\b(NativePeerConnection|webRtcOver|webRtc)\(""")

    private val exempt =
        mapOf(
            "RealUdpTransferTest" to "it is about the default memory, which the collector gives back",
            "WebRtcOwnerTest" to "its memory is also that of the network's threads, which end after the close",
            "MainThreadSessionTest" to "the same",
            "PeerConnectionDelegationTest" to "its sessions are the browser's",
        )

    @Test
    fun noTestMakesOneThatNobodyCounts() {
        val tests =
            File("src")
                .listFiles { set -> set.name.endsWith("Test") }
                .orEmpty()
                .flatMap { set -> set.walk().filter { it.extension == "kt" } }
        val making = tests.filter { makesOne.containsMatchIn(it.readText()) }
        assertTrue(making.size >= 5, "found only $making")
        val uncounted = making.filter { file -> file.readText().let { "SharedMemory()" !in it && "held.memory(" !in it } }
        assertEquals(exempt.keys, uncounted.map { it.nameWithoutExtension }.toSet())
    }
}
