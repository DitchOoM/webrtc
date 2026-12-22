package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.transportAddressOrNull
import com.ditchoom.webrtc.sctp.datachannel.BufferedAmount
import com.ditchoom.webrtc.sctp.datachannel.ChannelArrivals
import com.ditchoom.webrtc.sctp.datachannel.ChannelEnding
import com.ditchoom.webrtc.sctp.datachannel.ChannelListener
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConnection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.random.Random

/** The virtual network on this test's clock. Each datagram is lost with the probability [loss], drawn from [seed] once per datagram. */
internal fun TestScope.testNet(
    factory: BufferFactory = BufferFactory.Default,
    loss: Double = 0.0,
    seed: Long = 0L,
): VirtualIceNetwork =
    VirtualIceNetwork(factory) { currentTime * 1_000_000 }.also {
        val random = Random(seed)
        if (loss > 0.0) it.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> random.nextDouble() < loss }
    }

internal fun addressOf(
    ip: String,
    port: Int,
): TransportAddress = transportAddressOrNull(ip, port) ?: error("not an address: $ip")

/** One host end, the same in every generation. */
internal fun hostAt(
    ip: String,
    port: Int,
): IceGatheringPolicy = IceGatheringPolicy { GatherPlan(listOf(addressOf(ip, port))) }

/** One host end on the next port for each ICE generation: the outgoing generation's end is still open when the new one gathers. */
internal class GenerationalGathering(
    private val ip: String,
    firstPort: Int,
) : IceGatheringPolicy {
    private var nextPort = firstPort

    override suspend fun plan(): GatherPlan = GatherPlan(listOf(addressOf(ip, nextPort++)))
}

/**
 * Receive-side helpers for fixtures that assert on a data-channel message.
 *
 * They assert the **variant** first rather than quietly coercing: a `Text` read as bytes (or the reverse)
 * would let a fixture named for one message kind pass while exercising the other — the class of green
 * test this repo has been bitten by before.
 */
internal fun DataChannelPayload.expectBytes(): ReadBuffer =
    when (this) {
        is DataChannelPayload.Binary -> bytes
        is DataChannelPayload.Text -> kotlin.test.fail("expected a Binary message, got Text(\"$text\")")
    }

/** The message content as a string, whichever kind it arrived as — for round-trip content assertions. */
internal fun DataChannelPayload.contentAsString(): String =
    when (this) {
        is DataChannelPayload.Text -> text.toString()
        is DataChannelPayload.Binary -> {
            val out = StringBuilder()
            for (i in bytes.position() until bytes.limit()) out.append((bytes.get(i).toInt() and 0xFF).toChar())
            out.toString()
        }
    }

/** For a machine whose peer opens no channel, or none the test looks at. */
internal object NoArrivals : ChannelArrivals {
    override fun onChannel(config: DataChannelConfig): ChannelListener =
        object : ChannelListener {
            override val bufferedAmount = MutableStateFlow(BufferedAmount.ZERO)

            override fun onOpened(connection: DataChannelConnection) = Unit

            override fun onClosed(ending: ChannelEnding) = Unit
        }

    override fun onNoMoreChannels() = Unit
}
