package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The recorded walks of a QUIC client played to two peers. A recording tells of one connection, so these are the rules for what it leaves open:
 *
 * - an address the system has left while nothing got through stays dead until the system uses it again; one that worked goes on working;
 * - where the recording never left the first network ([WalkLink.OfTheFirstOnly]), the next one carries, with the delay of a recorded mobile network;
 * - after the walk everything carries again, on the last network that there was, so that a call that has lost its path must come back.
 */
class RecordedWalksTest {
    /** Whether an address is still there when the system has gone over to another one. */
    private enum class Left { Stays, Goes }

    private class Silences(
        val toPhone: Long,
        val toPeer: Long,
        /** The longest time in which no address of the phone carried: nothing can be shorter. */
        val dark: Long,
        val asked: Int,
    )

    private suspend fun RoamWorld.play(
        walk: RecordedWalk,
        left: Left,
    ): Silences {
        val begins = test.currentTime
        val random = Random(7)
        val stranded = HashSet<String>()

        fun now() = test.currentTime - begins

        fun window(at: Long) = walk.windows.firstOrNull { at < it.until } ?: AFTER

        fun of(
            ip: String,
            at: Long,
        ) = window(at).let { if (walk.link == WalkLink.OfTheFirstOnly && ip != ip(0)) AFTER else it }

        fun WalkWindow.isDead() = this is WalkWindow.Outage || (this is WalkWindow.Flowing && (lostFromPeer == ALL || lostToPeer == ALL))

        fun carries(
            ip: String,
            at: Long,
        ) = ip in phone.addresses.value && ip !in stranded && !of(ip, at).isDead()

        net.net.dropRule =
            VirtualDatagramNet.DropRule { from, to, _ ->
                val source = from.toTransportAddress().ip.toString()
                val isFromPhone = source != BOB
                val ip = if (isFromPhone) source else to.toTransportAddress().ip.toString()
                when (val w = of(ip, now())) {
                    is WalkWindow.Outage -> true
                    is WalkWindow.Flowing -> {
                        net.net.latencyNanos = random.nextLong(w.delay.first, w.delay.last + 1) * 1_000_000
                        val lost = if (isFromPhone) w.lostToPeer else w.lostFromPeer
                        ip !in phone.addresses.value || ip in stranded || random.nextInt(ALL) < lost
                    }
                }
            }
        val said =
            walk.said +
                if (walk.said.last() is SystemSaid.Uses) emptyList() else listOf(SystemSaid.Uses(walk.lasts, walk.said.lastNetwork(), 0))
        test.backgroundScope.launch {
            var ip = ip(0)
            for (words in said) {
                delay(words.at - now())
                when (words) {
                    is SystemSaid.NoNetwork -> {
                        phone.addresses.value = emptyList()
                        phone.noDefault()
                    }
                    is SystemSaid.NoAddress -> {
                        phone.addresses.value = emptyList()
                        phone.defaultIs("${words.network}")
                    }
                    is SystemSaid.Uses -> {
                        val next = ip(words.address)
                        if (next != ip && window(words.at - 1).isDead()) stranded += ip
                        stranded -= next
                        ip = next
                        phone.addresses.value = if (left == Left.Stays) (phone.addresses.value + next).distinct() else listOf(next)
                        phone.defaultIs("${words.network}", next)
                    }
                }
            }
        }
        var dark = 0L
        var since = 0L
        while (now() < walk.lasts + AFTERWARDS) {
            if (phone.addresses.value.any { carries(it, now()) }) since = now() else dark = maxOf(dark, now() - since)
            delay(10)
        }
        return Silences(phone.longestSilence(begins), peer.longestSilence(begins), dark, phone.asked.size)
    }

    private fun List<SystemSaid>.lastNetwork(): Int = filterIsInstance<SystemSaid.Uses>().lastOrNull()?.network ?: 0

    /**
     * The jitter of the checks and the delays are drawn from seeded sources and the time is virtual, so every figure is exact. A change that makes a call
     * a tenth of a second slower, or has the application asked once more, is seen here; whether it is wanted is for whoever changes [expected] to say.
     */
    private fun walks(
        hearing: Hearing,
        expected: List<String>,
    ) {
        val found = ArrayList<String>()
        val wrong = ArrayList<String>()
        for (walk in RECORDED_WALKS) {
            for (left in Left.entries) {
                runTest {
                    val world = RoamWorld(this, hearing = hearing)
                    world.connected()
                    val s = world.play(walk, left)
                    found += "${walk.name} | $left | ${s.dark} | ${s.toPhone} | ${s.toPeer} | ${s.asked}"
                    for (h in listOf(world.phone, world.peer)) {
                        if (h.got.map { it.first } != h.got.indices.toList()) wrong += "${walk.name}, $left: lost or twice"
                        if (currentTime - h.got.last().second > 1_000) wrong += "${walk.name}, $left: nothing flows at the end"
                    }
                }
            }
        }
        assertEquals(emptyList(), wrong)
        assertEquals(expected.joinToString("\n"), found.joinToString("\n"))
    }

    @Test
    fun withASystemThatTellsAll() = walks(Hearing.All, WALKS_WHEN_ALL_IS_TOLD)

    /** A dead network whose address stays is found by its silence. */
    @Test
    fun withASystemThatTellsAddresses() = walks(Hearing.Addresses, WALKS_WHEN_ADDRESSES_ARE_TOLD)

    /**
     * Then only the silence says it, and whoever is silent looks for another address himself. The data's timer runs out after one second, and the four
     * questions after it take 4.
     */
    @Test
    fun withASystemThatTellsNothing() = walks(Hearing.Nothing, WALKS_WHEN_NOTHING_IS_TOLD)

    private companion object {
        const val ALL = 1_000
        const val AFTERWARDS = 40_000L

        /** The delay of the mobile network in the walk "landing". */
        val AFTER = WalkWindow.Flowing(0, Long.MAX_VALUE, 100L..140L, lostToPeer = 0, lostFromPeer = 0)

        fun ip(address: Int) = "10.0.1.${1 + address}"
    }
}
