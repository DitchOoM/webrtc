package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualLoops
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The tests of whole sessions run on loops their own scope turns, for its clock. Over real sockets the network turns them. So each of those tests
 * runs here once more with a virtual network that does the same.
 */
class EveryTestOnHostedLoopsTest {
    /** The test classes that use [testNet], by the name of its file in their constants. */
    private fun sessionTests(): List<Class<*>> {
        val from =
            File(
                TwoPeers::class.java.protectionDomain.codeSource.location
                    .toURI(),
            )
        val classes = from.walk().filter { it.extension == "class" }.toList()
        val using =
            classes
                .filter { "com/ditchoom/webrtc/TestNetKt" in it.readText(Charsets.ISO_8859_1) }
                .map { it.name.removeSuffix(".class").substringBefore('$') }
                .toSet()
        return using
            .filter { it.endsWith("Test") && it != EveryTestOnHostedLoopsTest::class.simpleName }
            .map { Class.forName("com.ditchoom.webrtc.$it") }
            .sortedBy { it.name }
    }

    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns() {
        val tests = sessionTests()
        assertTrue(tests.size >= 30, "found only $tests")
        VirtualLoops.turnedBy = VirtualLoops.TurnedBy.Network
        val result =
            try {
                JUnitCore().run(Request.classes(*tests.toTypedArray()))
            } finally {
                VirtualLoops.turnedBy = VirtualLoops.TurnedBy.Sessions
            }
        assertEquals(emptyList(), result.failures.map { "${it.description}: ${it.exception}" })
        assertTrue(result.runCount >= 150, "ran only ${result.runCount}")
        println("${result.runCount} tests of ${tests.size} classes on hosted loops")
    }
}
