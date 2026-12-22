package com.ditchoom.webrtc.ice

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkState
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
