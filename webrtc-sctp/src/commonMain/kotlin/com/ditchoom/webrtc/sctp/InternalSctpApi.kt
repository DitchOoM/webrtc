package com.ditchoom.webrtc.sctp

/**
 * Marks what the modules of this library share and an application does not need: engines, machines and wire codecs. Its shape changes without
 * notice, and it is not part of what this library promises to keep.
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
public annotation class InternalSctpApi
