package com.ditchoom.webrtc

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * When a way counts as silent, when it is left for what, and which networks may be used is decided by socket's RouteSilence, RouteChoice and AllowedRoutes, for QUIC and for WebRTC. This library had its
 * own of each once, and two that decide the same come to differ.
 */
class OneRouteLogicTest {
    private val sources =
        File("..")
            .listFiles { file -> file.name == "webrtc" || file.name.startsWith("webrtc-") }
            .orEmpty()
            .flatMap { File(it, "src").listFiles { set -> set.name.endsWith("Main") }.orEmpty().toList() }
            .flatMap { it.walkTopDown().filter { file -> file.extension == "kt" } }
            .associate { it.name to it.readText() }

    private fun whoSays(words: String) = sources.filterValues { words in it }.keys

    @Test
    fun theSharedClassesDecideAndNothingBesideThem() {
        assertEquals(setOf("Questions.kt"), whoSays("RouteSilence("))
        assertEquals(setOf("SessionRoutes.kt"), whoSays("RouteChoice("))
        assertEquals(setOf("HostAddresses.kt"), whoSays("AllowedRoutes("))
        for (old in listOf(
            "MonitoredNetworks",
            "bindingOf(",
            "MovePolicy",
            "wantsMove",
            "wantsRestart",
            "silentFrom",
            "isStranded(",
            "onStranded",
        )) {
            assertEquals(emptySet(), whoSays(old), old)
        }
    }
}
