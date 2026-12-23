package com.ditchoom.webrtc

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A session in which nothing goes wrong reports no failure, from its first description to its close on both sides. */
class NothingToReportTest {
    @Test
    fun aSessionThatIsUsedAndClosedReportsNoFailure() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            val said = ArrayList<SessionDiagnostic>()
            for (pc in listOf(p.alice, p.bob)) backgroundScope.launch { pc.diagnostics.collect { said += it } }
            val channel = p.connect()
            assertEquals("hello", TwoPeers.echo(channel, "hello"))
            p.alice.close()
            p.bob.close()
            testScheduler.runCurrent()
            assertEquals(emptyList(), said.filterIsInstance<SessionDiagnostic.InternalFailure>())
        }
}
