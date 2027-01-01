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

    private fun wholeSessionsOnLoopsTheNetworkTurns(part: Int) {
        val all = sessionTests()
        assertTrue(all.size >= 30, "found only $all")
        // The thousand peers are a test of their own below: they are more of the time than all the other classes of their part together.
        val tests = all.filter { it != SharedPortThousandPeersTest::class.java }.filterIndexed { i, _ -> i % PARTS == part }
        runOnLoopsTheNetworkTurns(tests, "part $part of $PARTS")
    }

    private fun runOnLoopsTheNetworkTurns(
        tests: List<Class<*>>,
        what: String,
    ) {
        VirtualLoops.turnedBy = VirtualLoops.TurnedBy.Network
        val result =
            try {
                JUnitCore().run(Request.classes(*tests.toTypedArray()))
            } finally {
                VirtualLoops.turnedBy = VirtualLoops.TurnedBy.Sessions
            }
        assertEquals(emptyList(), result.failures.map { "${it.description}: ${it.exception}" })
        assertTrue(result.runCount >= tests.size, "ran only ${result.runCount}")
        println("${result.runCount} tests of ${tests.size} classes on hosted loops, $what")
    }

    // The classes in eight parts, every eighth one each: together they are many minutes on a slow runner.
    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns0() = wholeSessionsOnLoopsTheNetworkTurns(0)

    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns1() = wholeSessionsOnLoopsTheNetworkTurns(1)

    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns2() = wholeSessionsOnLoopsTheNetworkTurns(2)

    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns3() = wholeSessionsOnLoopsTheNetworkTurns(3)

    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns4() = wholeSessionsOnLoopsTheNetworkTurns(4)

    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns5() = wholeSessionsOnLoopsTheNetworkTurns(5)

    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns6() = wholeSessionsOnLoopsTheNetworkTurns(6)

    @Test
    fun wholeSessionsOnLoopsTheNetworkTurns7() = wholeSessionsOnLoopsTheNetworkTurns(7)

    @Test
    fun aThousandPeersOnOnePortOnLoopsTheNetworkTurns() =
        runOnLoopsTheNetworkTurns(listOf(SharedPortThousandPeersTest::class.java), "a thousand peers")

    private companion object {
        const val PARTS = 8
    }
}
