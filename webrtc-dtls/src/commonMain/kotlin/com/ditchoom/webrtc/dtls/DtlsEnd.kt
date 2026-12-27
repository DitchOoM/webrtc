@file:OptIn(InternalDtlsApi::class, ProtocolAuthor::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import kotlin.jvm.JvmInline

/**
 * How a DTLS association ended, from coarse to fine: [Closed] in order, [LinkLost] below it, or [Failed]. The cases right under [Failed] say whose matter
 * it is, and those in them what exactly happened. The coarse ones are complete and stay so; the fine ones may grow.
 *
 * ```
 * when (val why = reason.why) {
 *     DtlsEnd.Failed.NoAnswer -> tryAgain()
 *     is DtlsEnd.Failed.Peer.Unverified -> warn(why) // it is not who the signalling said
 *     is DtlsEnd.Failed.Peer -> report(why)
 *     is DtlsEnd.Failed.Here -> report(why)
 * }
 * ```
 */
public sealed interface DtlsEnd : DtlsState {
    /** One side said goodbye (a `close_notify`). */
    public data object Closed : DtlsEnd

    /** The way the association had is gone, and nobody said goodbye. */
    public class LinkLost
        @InternalDtlsApi
        constructor(
            public val why: DatagramRefusal.LinkRefusal,
        ) : DtlsEnd {
            override fun toString(): String = "DtlsEnd.LinkLost(why=$why)"
        }

    /** It could not come about, or could not go on. What to do about it is its [kind], as for the failures of the other protocols. */
    public sealed interface Failed :
        DtlsEnd,
        Failure {
        /** Nothing that could be used came from the peer in `handshakeTimeout`. */
        public data object NoAnswer : Failed {
            override val kind: FailureKind get() = FailureKind.noConnection

            override fun toString(): String = "DtlsEnd.Failed.NoAnswer"
        }

        /** What the peer said or is does not allow a session. */
        public sealed interface Peer : Failed {
            /** It has not shown to be the one the signalling spoke of. The two are tied together by the certificate's digest (RFC 8122), so it may be an attack. */
            public sealed interface Unverified : Peer {
                /** It sent no certificate (RFC 8827). */
                public data object NoCertificate : Unverified {
                    override val kind: FailureKind get() = FailureKind.notSecure

                    override fun toString(): String = "DtlsEnd.Failed.Peer.Unverified.NoCertificate"
                }

                /** Its certificate is not the one of the `a=fingerprint`. */
                public data object OtherCertificate : Unverified {
                    override val kind: FailureKind get() = FailureKind.notSecure

                    override fun toString(): String = "DtlsEnd.Failed.Peer.Unverified.OtherCertificate"
                }

                /** It did not prove that the certificate is its own, or that it heard what we said. */
                public data object NoProof : Unverified {
                    override val kind: FailureKind get() = FailureKind.notSecure

                    override fun toString(): String = "DtlsEnd.Failed.Peer.Unverified.NoProof"
                }
            }

            /** The two sides have not agreed on a handshake. */
            public sealed interface NotAgreed : Peer {
                /**
                 * It said something that does not fit: no version, cipher or group in common, or a message that has no place there. What it has not proven
                 * may have been damaged on the way, so this ends a handshake only when the peer repeats it and says nothing else.
                 */
                public data object NothingFits : NotAgreed {
                    override val kind: FailureKind get() = FailureKind.peerBroken

                    override fun toString(): String = "DtlsEnd.Failed.Peer.NotAgreed.NothingFits"
                }

                /**
                 * It took DTLS 1.2 and marked that it knows 1.3 (RFC 8446 section 4.1.3), so our offer of 1.3 did not reach it. It was offered again, and the
                 * peer stayed with 1.2.
                 */
                public data object Downgraded : NotAgreed {
                    override val kind: FailureKind get() = FailureKind.notSecure

                    override fun toString(): String = "DtlsEnd.Failed.Peer.NotAgreed.Downgraded"
                }
            }

            /** It broke off, with [code]. It had proven that the word is its own. */
            public sealed interface BrokeOff : Peer {
                public val code: DtlsAlertCode

                /** While the handshake ran. */
                public class InTheHandshake
                    @InternalDtlsApi
                    constructor(
                        override val code: DtlsAlertCode,
                    ) : BrokeOff {
                        override val kind: FailureKind get() = FailureKind.declined

                        override fun equals(other: Any?): Boolean = other is InTheHandshake && other.code == code

                        override fun hashCode(): Int = code.hashCode()

                        override fun toString(): String = "DtlsEnd.Failed.Peer.BrokeOff.InTheHandshake(code=${code.value})"
                    }

                /** Out of a session that was up. */
                public class Later
                    @InternalDtlsApi
                    constructor(
                        override val code: DtlsAlertCode,
                    ) : BrokeOff {
                        override val kind: FailureKind get() = FailureKind.noConnection

                        override fun equals(other: Any?): Boolean = other is Later && other.code == code

                        override fun hashCode(): Int = code.hashCode()

                        override fun toString(): String = "DtlsEnd.Failed.Peer.BrokeOff.Later(code=${code.value})"
                    }
            }

            /**
             * A description asks for another association than there is, and one connection has one only (RFC 8842 section 5.5). An ICE restart needs none:
             * it goes on under the one there is.
             */
            public sealed interface AnotherAssociation : Peer {
                /** Its `a=setup` turns the two roles round. */
                public data object OtherRoles : AnotherAssociation {
                    override val kind: FailureKind get() = FailureKind.declined

                    override fun toString(): String = "DtlsEnd.Failed.Peer.AnotherAssociation.OtherRoles"
                }

                /** Its `a=tls-id` or its `a=fingerprint` is another one than before. */
                public data object OtherIdentity : AnotherAssociation {
                    override val kind: FailureKind get() = FailureKind.declined

                    override fun toString(): String = "DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity"
                }
            }
        }

        /** It is this platform or this library that could not go on. */
        public sealed interface Here : Failed {
            /** This platform has no key agreement for a group that could be used. */
            public data object NoKeyAgreement : Here {
                override val kind: FailureKind get() = FailureKind.declined

                override fun toString(): String = "DtlsEnd.Failed.Here.NoKeyAgreement"
            }

            /** [cause] was thrown inside. */
            public class Threw
                @InternalDtlsApi
                constructor(
                    public val cause: Throwable,
                ) : Here {
                    override val kind: FailureKind get() = FailureKind.unexpected

                    override fun toString(): String = "DtlsEnd.Failed.Here.Threw(cause=$cause)"
                }
        }
    }
}

/** The description of a TLS alert, by its number (RFC 8446 section 6; IANA's TLS Alerts). */
@JvmInline
public value class DtlsAlertCode(
    public val value: Int,
)

/** Thrown inside when a handshake cannot be begun or gone on with here; it ends as [end]. */
@InternalDtlsApi
public class DtlsException(
    public val end: DtlsEnd.Failed,
    cause: Throwable? = null,
) : Exception(end.toString(), cause)
