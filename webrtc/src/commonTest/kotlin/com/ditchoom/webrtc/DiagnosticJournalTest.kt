package com.ditchoom.webrtc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Everybody who asks is told everything, or how much is missing. */
class DiagnosticJournalTest {
    private fun DiagnosticJournal.write(numbers: IntRange) {
        for (n in numbers) write(SessionDiagnostic.Missed(-n.toLong())) // any case will do; these are told apart by their count
    }

    private fun entries(numbers: IntRange) = numbers.map { SessionDiagnostic.Missed(-it.toLong()) }

    @Test
    fun aLateReaderGetsWhatWasSaidBefore() =
        runTest {
            val journal = DiagnosticJournal()
            journal.write(1..3)
            repeat(2) { assertEquals<List<SessionDiagnostic>>(entries(1..3), journal.take(3).toList()) }
            assertEquals<List<SessionDiagnostic>>(entries(1..3), journal.replayCache)
        }

    @Test
    fun oneThatComesAfterMoreThanIsKeptIsToldHowManyAreGone() =
        runTest {
            val journal = DiagnosticJournal()
            journal.write(1..100)
            assertEquals<List<SessionDiagnostic>>(listOf(SessionDiagnostic.Missed(36)) + entries(37..100), journal.take(65).toList())
        }

    /** The slow one misses some and knows how many; the one beside it has them all, and neither holds up whoever writes. */
    @Test
    fun aSlowReaderIsToldWhatItMissedAndDisturbsNobody() =
        runTest {
            val journal = DiagnosticJournal()
            val slow = ArrayList<SessionDiagnostic>()
            val quick = ArrayList<SessionDiagnostic>()
            val go = CompletableDeferred<Unit>()
            backgroundScope.launch {
                journal.collect {
                    slow += it
                    go.await()
                }
            }
            backgroundScope.launch { journal.collect { quick += it } }
            testScheduler.runCurrent()
            for (n in 1..100) {
                journal.write(n..n)
                testScheduler.runCurrent()
            }
            go.complete(Unit)
            testScheduler.runCurrent()
            assertEquals<List<SessionDiagnostic>>(entries(1..100), quick)
            assertEquals<List<SessionDiagnostic>>(entries(1..1) + SessionDiagnostic.Missed(35) + entries(37..100), slow)
        }
}
