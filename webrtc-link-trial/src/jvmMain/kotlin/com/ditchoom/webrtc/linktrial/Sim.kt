package com.ditchoom.webrtc.linktrial

import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next

/** Runs pumps on [net]'s manual clock until [done] or [limitNanos]: turn everything, then jump to the next event. */
class Sim(val net: VirtualNet) {
    private class Entry(val pump: Pump, var wake: Long = 0L)

    private val entries = ArrayList<Entry>()
    fun add(pump: Pump) { entries += Entry(pump) }

    fun runUntil(limitNanos: Long, done: () -> Boolean): Boolean {
        var idle = 0
        while (net.now.raw <= limitNanos) {
            net.advanceTo(net.now)
            var progressed = true
            var passes = 0
            while (progressed && passes++ < 50) {
                progressed = false
                val before = net.sentCount
                for (e in entries) {
                    val next = e.pump.turn(net.now)
                    e.wake = next.fold({ Long.MAX_VALUE }, { it.raw }, { net.now.raw }, { Long.MAX_VALUE })
                }
                net.advanceTo(net.now)
                if (net.sentCount != before) progressed = true
            }
            if (done()) return true
            val t = listOfNotNull(entries.minOfOrNull { it.wake }?.takeIf { it != Long.MAX_VALUE }, net.nextDelivery()).minOrNull() ?: return done()
            if (t <= net.now.raw) { if (++idle > 1000) return done() } else idle = 0
            net.advanceTo(Nanos(maxOf(t, net.now.raw)))
        }
        return done()
    }
}
