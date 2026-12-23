package com.ditchoom.webrtc.ice

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.jvm.JvmInline

/**
 * What of a [NetworkState] means that the set of local addresses may have changed: the rung and the link, without the verdict on
 * whether the internet is reachable.
 *
 * Android grants a link its internet capability up to a second before it confirms it, on every association. That is a new
 * [NetworkState] for a link whose addresses did not change, and without this it would cost a reading of the interface table each time.
 *
 * A key to compare, never a state: the monitor would not emit the one in it.
 */
@JvmInline
internal value class LinkTopology(
    private val key: NetworkState,
)

internal fun NetworkState.linkTopology(): LinkTopology =
    LinkTopology(if (this is NetworkState.Routable) NetworkState.Routable(id, InternetAccess.Unobserved) else this)

/**
 * How much a network promises, from nothing up. An address says nothing about it: a phone whose operator has no service for a while (Android's
 * `NOT_SUSPENDED`) keeps its address all the time.
 */
private enum class Promise { NoLink, LinkOnly, Blocked, Limited, Unconfirmed, Working }

private fun NetworkState.Up.promise(): Promise =
    when (this) {
        is NetworkState.LinkLocal -> Promise.LinkOnly
        is NetworkState.Routable ->
            when (internet) {
                is InternetAccess.Observed.Blocked -> Promise.Blocked
                InternetAccess.Observed.Limited -> Promise.Limited
                InternetAccess.Observed.Pending -> Promise.Unconfirmed
                InternetAccess.Observed.Confirmed, InternetAccess.Unobserved -> Promise.Working
            }
    }

/** Whether this is a sign that a path may work again after [before]: a network where there was none, another one, or the same one that promises more. */
internal fun NetworkState.isBetterThan(before: NetworkState): Boolean {
    if (this !is NetworkState.Up) return false
    val now = promise()
    return when (before) {
        NetworkState.Unknown -> false // the monitor has begun to look
        NetworkState.Offline -> now > Promise.Blocked
        is NetworkState.Up -> now > Promise.Blocked && (now > before.promise() || id != before.id)
    }
}

/** Emits each time the network gets better ([isBetterThan]). */
internal fun Flow<NetworkState>.improvements(): Flow<Unit> =
    flow {
        var before: NetworkState = NetworkState.Unknown
        collect {
            if (it.isBetterThan(before)) emit(Unit)
            before = it
        }
    }
