package com.ditchoom.webrtc.ice

import kotlin.time.Duration

/** How long a datagram of a check's size takes to the peer and back on the pair in use. */
@InternalIceApi
public sealed interface RoundTrip {
    /** No pair is in use, or its checks had to be sent more than once, so that an answer does not say to which it belongs. */
    @InternalIceApi
    public data object NotMeasured : RoundTrip

    /** By the last check that was sent once and whose answer verified. */
    @InternalIceApi
    public class Measured(
        public val time: Duration,
    ) : RoundTrip
}
