package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.EntropyRandom

/**
 * By how much the time between two checks differs from the last: from 0 to 1, another one each time (RFC 7675 section 5.1). It decides when a check goes
 * out and nothing else. Credentials, tie-breakers and transaction ids are not drawn from it, so whoever knows it can predict a time and no secret.
 */
@InternalIceApi
public fun interface Jitter {
    public fun next(): Double

    @InternalIceApi
    public companion object {
        public fun fresh(): Jitter = Jitter(EntropyRandom()::nextDouble)
    }
}
