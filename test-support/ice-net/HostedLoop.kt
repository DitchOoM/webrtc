package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.GroupOpened
import com.ditchoom.webrtc.ice.HostedEnd
import com.ditchoom.webrtc.ice.HostedMachine
import com.ditchoom.webrtc.ice.HostingLoop
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * A virtual network's loop that turns its machines itself, as the one over real sockets does: in [outside], which is not the session's scope, so
 * whatever holds up the session's does not hold up its machine. The order of its calls is that of socket's shared loop: commands first, then a turn,
 * and a [HostedMachine.close] from inside a flush ends it after that turn.
 */
internal class HostedLoop(
    val parked: ParkedLoop,
    private val outside: CoroutineScope,
    private val factory: BufferFactory,
) : HostingLoop {
    override fun now(): Nanos = parked.now()

    override val heard: Any get() = parked.heard

    override fun open(
        at: TransportAddress,
        fragmentation: EndFragmentation,
    ): EndOpened = parked.open(at, fragmentation)

    override fun openGroup(
        group: IpAddress,
        port: UShort,
    ): GroupOpened = parked.openGroup(group, port)

    override fun close() = parked.close()

    override fun host(
        machine: DatagramMachine,
        ended: (HostedEnd) -> Unit,
    ): HostedMachine = Hosted().also { outside.launch { it.run(DatagramHost(machine, factory), ended) } }

    fun wrapping(wrap: (ParkedLoop) -> ParkedLoop) = HostedLoop(wrap(parked), outside, factory)

    private inner class Hosted : HostedMachine {
        private val commands = Channel<LoopCommand>(Channel.UNLIMITED)
        private var closing = false

        override fun post(command: LoopCommand) {
            if (commands.trySend(command).isSuccess) parked.wake() else command.ended()
        }

        override fun wake() = parked.wake()

        override fun close() {
            closing = true
            parked.wake()
        }

        suspend fun run(
            host: DatagramHost,
            ended: (HostedEnd) -> Unit,
        ) {
            var how: HostedEnd = HostedEnd.Closed
            try {
                while (true) {
                    while (true) carryOut(commands.tryReceive().getOrNull() ?: break, host)
                    val wake = host.turn(parked.now())
                    if (closing) break
                    parked.park(wake)
                }
            } catch (_: CancellationException) {
                // The test is over.
            } catch (
                @Suppress("TooGenericExceptionCaught") threw: Throwable,
            ) {
                how = HostedEnd.Threw(threw)
            }
            host.close(parked.now())
            ended(how)
            commands.close()
            while (true) (commands.tryReceive().getOrNull() ?: break).ended()
        }

        private fun carryOut(
            command: LoopCommand,
            host: DatagramHost,
        ) {
            try {
                command.run(host, parked.now())
            } catch (
                @Suppress("TooGenericExceptionCaught") threw: Throwable,
            ) {
                command.ended()
                throw threw
            }
        }
    }
}

/** This loop with [wrap] before what it opens, whoever turns it. */
internal fun LoopNetwork.wrapping(wrap: (ParkedLoop) -> ParkedLoop): LoopNetwork =
    when (this) {
        is ParkedLoop -> wrap(this)
        is HostedLoop -> wrapping(wrap)
        is HostingLoop -> error("a wrapper for tests on the virtual network")
    }

/** Who turns the machines of the virtual networks made from now on: the sessions' scopes, or the network. One test sets it and sets it back. */
internal object VirtualLoops {
    enum class TurnedBy { Sessions, Network }

    var turnedBy = TurnedBy.Sessions
}
