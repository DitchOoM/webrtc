@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.Driven
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.driveDatagrams
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CoroutineScope

/** Hosts [machine] on [ends] of this network, on a loop of its own: a server, or a peer, beside the sessions. */
internal fun IceNetwork.serveOn(
    scope: CoroutineScope,
    machine: DatagramMachine,
    factory: BufferFactory,
    vararg ends: TransportAddress,
): DatagramLoop {
    val loop = enter()
    val driven = driveDatagrams(scope, loop, factory) { Driven(machine) }
    for (end in ends) {
        val opened = loop.open(end, EndFragmentation.Allowed) as EndOpened.Opened
        driven.post(LoopCommand { host, _ -> host.add(end.toPeerKey(), opened.link) })
    }
    return driven
}
