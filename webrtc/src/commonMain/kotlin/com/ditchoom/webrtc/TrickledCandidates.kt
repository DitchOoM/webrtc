package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.Ufrag
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What a connection trickles, kept for the application until it reads. What belongs to a generation that no applied description announces is
 * not told: a rollback takes back what nobody has read yet.
 *
 * Every function is called under the connection's negotiation lock; [channel] may be read from anywhere.
 */
internal class TrickledCandidates {
    private val _gathered = MutableStateFlow<List<GatheredTrickle>>(emptyList())

    /** All that was told of the generations that are announced, whether the application has read it or not. */
    val gathered: StateFlow<List<GatheredTrickle>> get() = _gathered

    private class Told(
        val ufrag: Ufrag,
        val trickle: IceTrickle,
    )

    val channel = Channel<IceTrickle>(Channel.UNLIMITED)

    private var announced: Set<Ufrag> = emptySet()

    /** What was put in [channel] since something was last taken back, read or not. */
    private var told: List<Told> = emptyList()

    /** From now on what [ufrag]'s generation gathers is told. */
    fun announce(ufrag: Ufrag) {
        announced = announced + ufrag
    }

    /** The description that announced [ufrag] is rolled back. */
    fun withdraw(ufrag: Ufrag) = keep(announced - ufrag)

    /** An exchange has settled on the generation of [ufrag], and the others are over. */
    fun keepOnly(ufrag: Ufrag) = keep(setOf(ufrag))

    fun tell(
        ufrag: Ufrag,
        trickle: IceTrickle,
    ) {
        if (ufrag !in announced || channel.trySend(trickle).isFailure) return
        told = told + Told(ufrag, trickle)
        _gathered.value += GatheredTrickle(ufrag.value, trickle)
    }

    fun close() {
        channel.close()
    }

    private fun keep(ufrags: Set<Ufrag>) {
        announced = ufrags
        _gathered.value = _gathered.value.filter { Ufrag(it.ufrag) in ufrags }
        val valid = told.filter { it.ufrag in ufrags }
        if (valid.size == told.size) return
        val unread = generateSequence { channel.tryReceive().getOrNull() }.toList()
        told = valid.filter { t -> unread.any { it === t.trickle } }
        for (t in told) channel.trySend(t.trickle)
    }
}
