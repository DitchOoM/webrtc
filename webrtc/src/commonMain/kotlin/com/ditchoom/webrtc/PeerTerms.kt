package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.CertificateFingerprint
import com.ditchoom.webrtc.ice.IceCredentials
import com.ditchoom.webrtc.ice.IcePassword
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sdp.DataChannelSection
import com.ditchoom.webrtc.sdp.Fingerprint
import com.ditchoom.webrtc.sdp.MediaDescription
import com.ditchoom.webrtc.sdp.Mid
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SdpSection
import com.ditchoom.webrtc.sdp.SessionDescription
import com.ditchoom.webrtc.sdp.SetupRole
import com.ditchoom.webrtc.sdp.TlsId
import com.ditchoom.webrtc.sdp.TlsIdAttribute
import com.ditchoom.webrtc.sdp.dataChannelSection
import com.ditchoom.webrtc.sdp.fingerprints
import com.ditchoom.webrtc.sdp.icePacing
import com.ditchoom.webrtc.sdp.icePwd
import com.ditchoom.webrtc.sdp.iceUfrag
import com.ditchoom.webrtc.sdp.maxMessageSizeAttribute
import com.ditchoom.webrtc.sdp.setup
import com.ditchoom.webrtc.sdp.tlsId
import kotlin.time.Duration

/** What a description of the peer's says about the session. Reading it changes nothing. */
internal class PeerTerms private constructor(
    val credentials: IceCredentials,
    /** How often the peer proposes to start a connectivity check. */
    val icePacing: Duration,
    val setup: Declared<SetupRole>,
    val tlsId: Declared<TlsId>,
    val fingerprints: PeerFingerprints,
    val messageLimit: Declared<PeerMessageLimit>,
    /** The `a=candidate` values, which belong to the generation of [credentials] whatever they say themselves. */
    val candidates: List<String>,
    private val transport: TransportSections,
) {
    /** The sections the data channel's transport carries: its own and those bundled with it. */
    private class TransportSections(
        val mids: Set<Mid>,
        val indexes: Set<Int>,
    )

    /** Whether a candidate for [section] is one for the data channel's transport. */
    fun carries(section: MediaSection): Boolean =
        when (section) {
            is MediaSection.ByMid -> section.mid in transport.mids
            is MediaSection.ByIndex -> section.index in transport.indexes
        }

    /** An attribute a description may leave out; what it then means is the reader's to say. */
    sealed interface Declared<out T> {
        data object Not : Declared<Nothing>

        class As<T>(
            val value: T,
        ) : Declared<T>
    }

    /** Whether these terms come from an ICE restart of the peer's since [earlier]: its ufrag or its password has changed (RFC 9429 section 5.10). */
    fun restartSince(earlier: PeerTerms): Boolean = credentials != earlier.credentials

    /** These terms, with the tls-id of [earlier] where they give none: an absent one says nothing about the association (RFC 8842). */
    fun after(earlier: PeerTerms): PeerTerms =
        when (tlsId) {
            is Declared.As -> this
            Declared.Not -> PeerTerms(credentials, icePacing, setup, earlier.tlsId, fingerprints, messageLimit, candidates, transport)
        }

    companion object {
        /** @throws WebRtcException when there are no ICE credentials or no usable fingerprint, which every description must have (RFC 9429 section 5.8.3). */
        fun of(
            description: SessionDescription,
            spokesman: Spokesman,
        ): PeerTerms {
            val sections = description.transportSections(spokesman)
            return PeerTerms(
                credentials = description.iceCredentials(spokesman) ?: throw unusable(SdpRejectReason.MissingIceCredentials),
                icePacing = description.icePacing(),
                setup = declared(sections.firstNotNullOfOrNull { it.setup() }),
                tlsId = declared(sections.firstNotNullOfOrNull { (it.tlsId() as? TlsIdAttribute.Present)?.tlsId }),
                fingerprints = PeerFingerprints.of(sections.map { it.fingerprints() }.firstOrNull { it.isNotEmpty() }.orEmpty()),
                // Of the data channel section only: another section says nothing about the association (RFC 8841 section 6).
                messageLimit =
                    when (val section = description.dataChannelSection()) {
                        DataChannelSection.Absent -> Declared.Not
                        is DataChannelSection.Present -> Declared.As(section.media.maxMessageSizeAttribute().asPeerMessageLimit())
                    },
                candidates =
                    sections
                        .filterIsInstance<MediaDescription>()
                        .map { it.candidates() }
                        .firstOrNull { it.isNotEmpty() }
                        .orEmpty(),
                transport = description.sectionsOfTheTransport(),
            )
        }

        private fun SessionDescription.sectionsOfTheTransport(): TransportSections {
            val data = dataSection()
            val mids = bundleGroups().firstOrNull { data?.mid() in it }?.toSet() ?: setOfNotNull(data?.mid())
            val indexes = mediaDescriptions.indices.filter { mediaDescriptions[it] === data || mediaDescriptions[it].mid() in mids }.toSet()
            return TransportSections(mids, indexes)
        }

        private fun <T : Any> declared(value: T?): Declared<T> = if (value == null) Declared.Not else Declared.As(value)
    }
}

/** Which section of a bundle speaks for the transport they share (RFC 9143 section 7). */
internal enum class Spokesman {
    /** In a first offer, each for itself: the peer may take any of them out of the bundle. One that says nothing leaves it to the tagged one. */
    EachSection,

    /** In every later description, the tagged one, which is the first of the group. What the others say of the transport is not read. */
    TaggedSection,
}

/** The data channel's section, or the first one of a description that has none. */
private fun SessionDescription.dataSection(): MediaDescription? =
    when (val section = dataChannelSection()) {
        is DataChannelSection.Present -> section.media
        DataChannelSection.Absent -> mediaDescriptions.firstOrNull()
    }

/** Where the transport of the data channel is described, the one that counts first; the session speaks for sections that say nothing. */
private fun SessionDescription.transportSections(spokesman: Spokesman): List<SdpSection> {
    val data = dataSection()
    val mid = data?.mid()
    val tagged = bundleGroups().firstOrNull { mid in it }?.firstOrNull()?.let(::mediaFor)
    return when (spokesman) {
        Spokesman.EachSection -> listOfNotNull(data, tagged, this)
        Spokesman.TaggedSection -> listOfNotNull(tagged ?: data, this)
    }
}

/** The ICE credentials of the data channel's transport, or null when one of the two is missing where the other one is. */
internal fun SessionDescription.iceCredentials(spokesman: Spokesman): IceCredentials? {
    val section = transportSections(spokesman).firstOrNull { it.iceUfrag() != null || it.icePwd() != null } ?: return null
    return IceCredentials(Ufrag(section.iceUfrag()?.ifEmpty { null } ?: return null), IcePassword(section.icePwd() ?: return null))
}

/** The `a=setup` of the data channel's transport, or null when there is none. */
internal fun SessionDescription.transportSetup(spokesman: Spokesman): SetupRole? =
    transportSections(spokesman).firstNotNullOfOrNull { it.setup() }

/**
 * The `a=fingerprint` lines of a description (RFC 8122 section 5). Two are equal when they name the same digests, in any order and
 * spelling; a changed set asks for a new DTLS association (RFC 8842 section 3.1).
 */
internal class PeerFingerprints private constructor(
    private val lines: Set<Line>,
    /**
     * What the peer's certificate is compared with, never empty. RFC 8122 section 5 has an endpoint take the lines of the hash function it
     * prefers and match the certificate against any one of them. SHA-256 is the one the RFC prefers, WebRTC requires (RFC 8827 section 6.5)
     * and this library computes; lines of other functions are not compared, and never count as a match.
     */
    val promised: PromisedFingerprints,
) {
    private data class Line(
        val hash: String,
        val digits: String,
    )

    override fun equals(other: Any?): Boolean = other is PeerFingerprints && other.lines == lines

    override fun hashCode(): Int = lines.hashCode()

    companion object {
        private const val SHA_256 = "sha-256"
        private val SHA_256_DIGITS = Regex("[0-9a-f]{64}")

        /** @throws WebRtcException when none of them can be compared: the peer could never be verified (RFC 8827 section 6.5). */
        fun of(fingerprints: List<Fingerprint>): PeerFingerprints {
            val lines =
                fingerprints
                    .map {
                        Line(
                            it.hashFunction.lowercase(),
                            it.value
                                .trim()
                                .replace(":", "")
                                .lowercase(),
                        )
                    }.toSet()
            val digests =
                lines
                    .filter { it.hash == SHA_256 && SHA_256_DIGITS.matches(it.digits) }
                    .map { CertificateFingerprint.ofHex(it.digits) }
                    .toSet()
            if (digests.isEmpty()) throw unusable(SdpRejectReason.NoUsableFingerprint)
            return PeerFingerprints(lines, PromisedFingerprints(digests))
        }
    }
}

/** What the peer's certificate must be: one of these. */
internal class PromisedFingerprints(
    val digests: Set<CertificateFingerprint>,
)
