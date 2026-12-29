package com.ditchoom.webrtc.harness

import com.ditchoom.network.NetworkKind
import com.ditchoom.webrtc.ice.DefaultNetwork
import com.ditchoom.webrtc.ice.DefaultNetworks
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NetworkImprovements
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * What a phone hears and Linux does not say: which network the system sends by. It is the one of [first], and after [move] the one of [second], which comes
 * beside it.
 */
internal class ToldDefaultNetwork(
    private val first: Set<IpAddress>,
    private val second: IpAddress,
) : NetworkMonitor,
    NetworkImprovements,
    DefaultNetworks {
    private val network = MutableStateFlow<DefaultNetwork>(DefaultNetwork.Is(NetworkId("first"), first, NetworkKind.Ethernet))

    val hasMoved: Boolean get() = network.value == moved

    private val moved = DefaultNetwork.Is(NetworkId("second"), setOf(second), NetworkKind.Ethernet)

    fun move() {
        network.value = moved
    }

    override fun interfaces(): List<LocalInterface> =
        first.map { LocalInterface(NetworkId("first"), TransportAddress(it, 0u)) } +
            if (hasMoved) listOf(LocalInterface(NetworkId("second"), TransportAddress(second, 0u))) else emptyList()

    /** Says nothing, and goes on: the session listens to the others for as long as this lasts. */
    override val changes: Flow<List<LocalInterface>> = MutableSharedFlow()
    override val improvements: Flow<Unit> = emptyFlow()
    override val defaultNetwork: Flow<DefaultNetwork> get() = network
}
