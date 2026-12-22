package com.ditchoom.webrtc.dtls

/** Marks what the session layer of this library needs of this module and an application does not. Its shape changes without notice. */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal to the WebRTC library's modules; it changes without notice.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.CONSTRUCTOR)
public annotation class InternalDtlsApi
