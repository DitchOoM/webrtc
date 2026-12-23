package com.ditchoom.webrtc.ice

/**
 * Marks what the modules of this library share and an application does not need: the ICE machine and its parts, the loop that drives
 * them, and what a network must do for that loop. Its shape changes without notice.
 *
 * An application passes an [IceNetwork] around without this; implementing one needs it.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal to the WebRTC library's modules; it changes without notice.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
public annotation class InternalIceApi
