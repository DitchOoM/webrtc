@file:OptIn(ExperimentalForInheritanceCoroutinesApi::class)

package com.ditchoom.webrtc

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.update

/**
 * The last [KEPT] diagnostics of a connection and how many there were before them. Writing never waits for a reader. Each reader goes
 * through all of them at its own pace, and is told how many it has missed when it falls behind by more than that.
 */
internal class DiagnosticJournal : SharedFlow<SessionDiagnostic> {
    private class Page(
        /** How many were written before the first of [entries]. */
        val before: Long,
        val entries: List<SessionDiagnostic>,
    )

    private val page = MutableStateFlow(Page(0, emptyList()))

    override val replayCache: List<SessionDiagnostic> get() = page.value.entries

    fun write(diagnostic: SessionDiagnostic) =
        page.update {
            val overflow = if (it.entries.size == KEPT) 1 else 0
            Page(it.before + overflow, it.entries.drop(overflow) + diagnostic)
        }

    override suspend fun collect(collector: FlowCollector<SessionDiagnostic>): Nothing {
        var read = 0L
        page.collect { now ->
            if (now.before > read) {
                collector.emit(SessionDiagnostic.Missed(now.before - read))
                read = now.before
            }
            for (i in (read - now.before).toInt() until now.entries.size) {
                collector.emit(now.entries[i])
                read++
            }
        }
    }

    companion object {
        /** Diagnostics come in bursts: a restart drops a handful of candidates, a lost interface refuses a few datagrams. */
        const val KEPT = 64
    }
}
