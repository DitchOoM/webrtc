package com.ditchoom.webrtc.ice

/** The JDK binds a socket to an address and to nothing else. */
internal actual fun systemAddressNetworks(): AddressNetworks = AddressNetworks.ByAddress
