package com.ditchoom.webrtc.ice

import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.canRouteOffLink
import com.ditchoom.webrtc.stun.IpAddress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlin.jvm.JvmInline
import com.ditchoom.address.IpAddress as SocketIpAddress
import com.ditchoom.network.NetworkId as SystemNetworkId
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor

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

/** The default network as this monitor tells it. One that does not say which addresses a network has (Linux, the JVM, Node) tells nothing. */
internal fun SocketNetworkMonitor.defaultNetworks(): Flow<DefaultNetwork> = combine(state, linkAddresses, ::defaultNetworkOf)

internal fun defaultNetworkOf(
    state: NetworkState,
    addresses: LinkAddresses,
): DefaultNetwork =
    when (addresses) {
        LinkAddresses.NotReported -> DefaultNetwork.Untold
        is LinkAddresses.Reported ->
            when (state) {
                NetworkState.Unknown -> DefaultNetwork.Untold
                NetworkState.Offline, is NetworkState.LinkLocal -> DefaultNetwork.None
                is NetworkState.Routable ->
                    if (state.canRouteOffLink) {
                        // The two flows are read one after the other: until both speak of the same network it has no address yet.
                        DefaultNetwork.Is(
                            state.id.asOurs(),
                            addresses.byLink[state.id].orEmpty().mapTo(LinkedHashSet()) { it.asOurs() },
                            state.id.kindOrNone(),
                        )
                    } else {
                        DefaultNetwork.None
                    }
            }
    }

private fun SystemNetworkId.kindOrNone(): NetworkKind =
    when (this) {
        is SystemNetworkId.Link -> kind
        is SystemNetworkId.KindOnly -> kind
        SystemNetworkId.Unidentified -> NetworkKind.Other("")
    }

/** The name a network of the system has with us, wherever it is named. */
internal fun SystemNetworkId.asOurs(): NetworkId = NetworkId(toString())

internal fun SocketIpAddress.asOurs(): IpAddress =
    when (this) {
        is SocketIpAddress.V4 -> IpAddress.V4(bits.toUInt())
        is SocketIpAddress.V6 -> IpAddress.V6(hi.toULong(), lo.toULong())
    }

internal fun IpAddress.asSystems(): SocketIpAddress =
    when (this) {
        is IpAddress.V4 -> SocketIpAddress.V4(bits.toInt())
        is IpAddress.V6 -> SocketIpAddress.V6(hi.toLong(), lo.toLong())
    }
