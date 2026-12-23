package com.ditchoom.datagramsim

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet

/**
 * From now on what the end [real] sends arrives from [appearsAs], and what is sent to [appearsAs] is lost: a translator in the middle of a
 * session that does not know the way back. Unlike a new address after [VirtualDatagramNet.rebind], answering where a datagram came from
 * reaches nobody, while whoever goes on sending to [real] still does. Hosts that share their connection with virtual machines do this.
 *
 * It uses nothing but the network, so any protocol's test can have it.
 */
internal fun VirtualDatagramNet.translateOneWay(
    real: PeerKey,
    appearsAs: PeerKey,
) {
    check(rebind(real, appearsAs) == VirtualDatagramNet.Rebound.Done) { "$real cannot appear as $appearsAs" }
    val before = dropRule
    dropRule = VirtualDatagramNet.DropRule { from, to, index -> to == appearsAs || before.drops(from, to, index) }
}
