@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Finds whom a datagram is for by three words that are read from it. One thread looks up while others change it, and nobody waits: a bucket is a
 * chain that is never changed, only replaced. A look-up makes no object.
 *
 * The number of buckets is fixed. How many keys there are is for its user to bound.
 */
internal class RouteTable<T : Any>(
    private val nobody: T,
) {
    private sealed interface Chain<out T> {
        data object End : Chain<Nothing>

        class Link<T>(
            val a: Long,
            val b: Long,
            val c: Long,
            val to: T,
            val next: Chain<T>,
        ) : Chain<T>
    }

    private val buckets = AtomicArray<Chain<T>>(Array(BUCKETS) { Chain.End })

    /** Whom [a], [b] and [c] name, or [nobody]. */
    fun find(
        a: Long,
        b: Long,
        c: Long,
    ): T = find(buckets.loadAt(bucketOf(a, b, c)), a, b, c)

    private fun find(
        chain: Chain<T>,
        a: Long,
        b: Long,
        c: Long,
    ): T {
        var at = chain
        while (at is Chain.Link) {
            if (at.a == a && at.b == b && at.c == c) return at.to
            at = at.next
        }
        return nobody
    }

    /** The three words name [to] from now on, whomever they named before. */
    fun set(
        a: Long,
        b: Long,
        c: Long,
        to: T,
    ) = change(bucketOf(a, b, c)) { chain -> Chain.Link(a, b, c, to, without(chain, a, b, c)) }

    /** The three words name [to] from now on, unless they name somebody. Whether they name [to] now. */
    fun setIfFree(
        a: Long,
        b: Long,
        c: Long,
        to: T,
    ): Boolean {
        val bucket = bucketOf(a, b, c)
        while (true) {
            val chain = buckets.loadAt(bucket)
            val held = find(chain, a, b, c)
            if (held !== nobody) return held === to
            if (buckets.compareAndSetAt(bucket, chain, Chain.Link(a, b, c, to, chain))) return true
        }
    }

    /** The three words name nobody any more, if it was [from] they named. */
    fun remove(
        a: Long,
        b: Long,
        c: Long,
        from: T,
    ) = change(bucketOf(a, b, c)) { chain -> if (find(chain, a, b, c) === from) without(chain, a, b, c) else chain }

    private inline fun change(
        bucket: Int,
        next: (Chain<T>) -> Chain<T>,
    ) {
        while (true) {
            val chain = buckets.loadAt(bucket)
            if (buckets.compareAndSetAt(bucket, chain, next(chain))) return
        }
    }

    private fun without(
        chain: Chain<T>,
        a: Long,
        b: Long,
        c: Long,
    ): Chain<T> {
        var rest: Chain<T> = Chain.End
        var at = chain
        while (at is Chain.Link) {
            if (at.a != a || at.b != b || at.c != c) rest = Chain.Link(at.a, at.b, at.c, at.to, rest)
            at = at.next
        }
        return rest
    }

    /** Calls [each] for everybody who is named, once for every key. */
    fun forEach(each: (T) -> Unit) {
        for (bucket in 0 until BUCKETS) {
            var at = buckets.loadAt(bucket)
            while (at is Chain.Link) {
                each(at.to)
                at = at.next
            }
        }
    }

    /** How many keys there are whose third word [counts]. */
    fun count(counts: (Long) -> Boolean): Int {
        var n = 0
        for (bucket in 0 until BUCKETS) {
            var at = buckets.loadAt(bucket)
            while (at is Chain.Link) {
                if (counts(at.c)) n++
                at = at.next
            }
        }
        return n
    }

    private fun bucketOf(
        a: Long,
        b: Long,
        c: Long,
    ): Int {
        var h = (a xor (b * MIX)) * MIX
        h = ((h xor (h ushr Int.SIZE_BITS)) xor c) * MIX
        return (h ushr (Long.SIZE_BITS - BUCKET_BITS)).toInt()
    }

    private companion object {
        /** For some ten thousand sessions with a handful of keys each, a look-up compares a handful of keys. It takes 64 to 128 KiB. */
        const val BUCKET_BITS = 14
        const val BUCKETS = 1 shl BUCKET_BITS

        /** Odd, with its bits spread: 2 to the 64th over the golden ratio. */
        const val MIX = -0x61c8864680b583ebL
    }
}
