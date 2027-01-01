package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.transportAddressOrNull
import com.ditchoom.webrtc.sctp.datachannel.BufferedAmount
import com.ditchoom.webrtc.sctp.datachannel.ChannelArrivals
import com.ditchoom.webrtc.sctp.datachannel.ChannelEnding
import com.ditchoom.webrtc.sctp.datachannel.ChannelListener
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConnection
import com.ditchoom.webrtc.sctp.datachannel.WaitingMessages
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.random.Random
import kotlin.time.Duration

/** The virtual network on this test's clock, for a [sessionTest]. Each datagram is lost with the probability [loss], drawn from [seed] once per datagram. */
internal fun TestScope.testNet(
    factory: BufferFactory = BufferFactory.Default,
    loss: Double = 0.0,
    seed: Long = 0L,
    latency: Duration = Duration.ZERO,
    slots: Int = 256,
    wakes: VirtualIceNetwork.Wakes = VirtualIceNetwork.Wakes.Everybody,
): VirtualIceNetwork =
    VirtualIceNetwork(factory, latency.inWholeNanoseconds, outside = backgroundScope, slots, wakes) { currentTime * 1_000_000 }.also {
        coroutineContext.held.network(it)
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

/** What the next message says, whichever kind it is, a byte for a character. Reading goes on with the one after it. */
internal suspend fun DataChannel.nextText(): String = next { it.contentAsString() }

/** What [read] makes of the next message. */
internal suspend fun <T> DataChannel.next(read: (ReceivedMessage) -> T): T {
    val enough = Enough()
    val got = ArrayList<T>()
    try {
        val end =
            receiveEach {
                got += read(it)
                throw enough
            }
        throw AssertionError("no message, and the channel ended: $end")
    } catch (_: Enough) {
        return got.single()
    }
}

private class Enough : Exception()

/** Sends back whatever comes, as it came, until the channel is over; how that came about. */
internal suspend fun DataChannel.echoAll(): ChannelEnd =
    receiveEach {
        when (it) {
            is ReceivedMessage.Text -> send(it.text).getOrElse { } // a send after the end is the end already
            is ReceivedMessage.Binary -> send(it.bytes).getOrElse { }
        }
    }

internal fun ReceivedMessage.contentAsString(): String =
    when (this) {
        is ReceivedMessage.Text -> text
        is ReceivedMessage.Binary -> {
            val out = StringBuilder()
            for (i in 0 until bytes.remaining) out.append((bytes[i].toInt() and 0xFF).toChar())
            out.toString()
        }
    }

/** For a machine whose peer opens no channel, or none the test looks at. */
internal object NoArrivals : ChannelArrivals {
    override fun onChannel(config: DataChannelConfig): ChannelListener =
        object : ChannelListener {
            override val bufferedAmount = MutableStateFlow(BufferedAmount.ZERO)
            override val waiting = WaitingMessages()

            override fun onOpened(connection: DataChannelConnection) = Unit

            override fun onClosed(ending: ChannelEnding) = Unit

            override fun onNothingUnread() = Unit
        }

    override fun onNoMoreChannels() = Unit
}
