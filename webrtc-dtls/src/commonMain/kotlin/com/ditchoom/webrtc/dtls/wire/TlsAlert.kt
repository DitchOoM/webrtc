package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.dtls.DtlsAlertCode

/** What an authenticated alert means for the session (RFC 5246 section 7.2, RFC 8446 section 6). */
internal sealed interface TlsAlert {
    /** The peer ended the session in order. */
    data object CloseNotify : TlsAlert

    /** The session is over because of the error [code]. */
    class Fatal(
        val code: DtlsAlertCode,
    ) : TlsAlert

    /** A warning, or not an alert at all. */
    data object Ignorable : TlsAlert

    companion object {
        private const val SIZE = 2
        private const val LEVEL_WARNING = 1
        private const val CLOSE_NOTIFY = 0
        private const val USER_CANCELED = 90

        /** Version 1.3 has no warnings: there every alert but close_notify and user_canceled is fatal whatever its level. */
        fun parse(
            content: ReadBuffer,
            version: ProtocolVersion,
        ): TlsAlert {
            if (content.remaining() != SIZE) return Ignorable
            val level = content.u8(content.position())
            return when (val code = content.u8(content.position() + 1)) {
                CLOSE_NOTIFY -> CloseNotify
                USER_CANCELED -> Ignorable
                else -> if (level == LEVEL_WARNING && version == ProtocolVersion.Dtls12) Ignorable else Fatal(DtlsAlertCode(code))
            }
        }
    }
}
