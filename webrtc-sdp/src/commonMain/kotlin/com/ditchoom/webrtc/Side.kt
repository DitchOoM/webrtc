package com.ditchoom.webrtc

/** One of the two ends of a connection: who closed it, who wrote a description. */
public enum class Side {
    /** This one. */
    Here,

    /** The other one. */
    Peer,
}
