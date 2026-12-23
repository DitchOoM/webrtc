package com.ditchoom.webrtc

/** What a phone's network did on a walk and what its system said, as recorded. All times are milliseconds from the walk's start. */
internal class RecordedWalk(
    val name: String,
    val link: WalkLink,
    val windows: List<WalkWindow>,
    val said: List<SystemSaid>,
    val lasts: Long,
)

/** Of which network [RecordedWalk.windows] speak. */
internal enum class WalkLink {
    OfEveryNetwork,

    /** The recording stayed on the first network and knows nothing of the one the system went over to. */
    OfTheFirstOnly,
}

internal sealed interface WalkWindow {
    val from: Long
    val until: Long

    class Outage(
        override val from: Long,
        override val until: Long,
    ) : WalkWindow

    /** Each datagram takes a time in [delay]; of a thousand sent, so many are lost. */
    class Flowing(
        override val from: Long,
        override val until: Long,
        val delay: LongRange,
        val lostToPeer: Int,
        val lostFromPeer: Int,
    ) : WalkWindow
}

/** All that the system says from [at] on. A network that is back has the number it had; so has an address. */
internal sealed interface SystemSaid {
    val at: Long

    class NoNetwork(
        override val at: Long,
    ) : SystemSaid

    class NoAddress(
        override val at: Long,
        val network: Int,
    ) : SystemSaid

    class Uses(
        override val at: Long,
        val network: Int,
        val address: Int,
    ) : SystemSaid
}
