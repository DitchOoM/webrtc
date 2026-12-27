package com.ditchoom.webrtc.ice

/** Darwin chooses the interface by a bound socket's address. Linux needs a rule of its administrator for that, and socket's engine binds to no interface. */
internal actual fun systemAddressNetworks(): AddressNetworks = AddressNetworks.ByAddress
