package com.ditchoom.webrtc.sdp

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A run of SDP lines that carries `a=` attributes — either the session block ([SessionDescription])
 * or one media block ([MediaDescription]). RFC 8866 §5.13 attributes appear in both, and the JSEP
 * ICE/DTLS parameters (`a=ice-ufrag`, `a=ice-pwd`, `a=fingerprint`, `a=setup`) may sit at session
 * level as a default or be overridden per media section (RFC 8829 §5.2.1) — so the typed interpreters
 * that read them are shared here rather than duplicated.
 *
 * Every interpreter is **null/empty on malformed** (never a throw) and reads from the retained
 * verbatim [lines]; nothing is precomputed, mirroring STUN's on-demand `asXxx` attribute readers.
 */
@InternalSdpApi
public sealed interface SdpSection {
    /** The verbatim lines of this section, in order (excluding the `m=` line for a media section). */
    public val lines: List<SdpLine>
}

/** Every `a=<name>:<value>` value for [name], in document order (property attributes are skipped). */
@InternalSdpApi
public fun SdpSection.attributeValues(name: String): List<String> =
    lines.mapNotNull { line ->
        line.attribute()?.takeIf { it.name == name }?.value
    }

/** The first `a=<name>:<value>` value for [name], or null if absent (or the attribute has no value). */
@InternalSdpApi
public fun SdpSection.firstAttributeValue(name: String): String? = attributeValues(name).firstOrNull()

/** True if a property (flag) attribute `a=<name>` (no value) is present — e.g. `a=end-of-candidates`. */
@InternalSdpApi
public fun SdpSection.hasFlag(name: String): Boolean =
    lines.any { line ->
        val attr = line.attribute()
        attr != null && attr.name == name && attr.value == null
    }

/** The ICE username fragment (`a=ice-ufrag`, RFC 8839 §5.4), or null. */
@InternalSdpApi
public fun SdpSection.iceUfrag(): String? = firstAttributeValue("ice-ufrag")

/** The ICE password (`a=ice-pwd`, RFC 8839 §5.4), or null. */
@InternalSdpApi
public fun SdpSection.icePwd(): String? = firstAttributeValue("ice-pwd")

internal const val ICE_PACING = "ice-pacing"

/** What a description without `a=ice-pacing` means (RFC 8839 section 5.5). */
@InternalSdpApi
public val DEFAULT_ICE_PACING: Duration = 50.milliseconds

/** How often the peer proposes to start a connectivity check. A value that is not a number of one to ten digits is as good as none. */
@InternalSdpApi
public fun SessionDescription.icePacing(): Duration {
    val value = firstAttributeValue(ICE_PACING) ?: return DEFAULT_ICE_PACING
    val isNumber = value.length in 1..10 && value.all { it in '0'..'9' }
    return if (isNumber) value.toLong().milliseconds else DEFAULT_ICE_PACING
}

/** The negotiated DTLS role (`a=setup`, RFC 8842), or null if absent/unrecognized. */
@InternalSdpApi
public fun SdpSection.setup(): SetupRole? = firstAttributeValue("setup")?.let(SetupRole::fromToken)

/**
 * The DTLS association identifier (`a=tls-id`, RFC 8842 §5.3) declared by this section.
 *
 * The only interpreter here that does **not** collapse to a nullable, because absent and malformed are
 * different answers to the §5.5 question "does this description want the association we already have?".
 * Absent is legal (the attribute is optional and nobody in our interop matrix emits it) and means "fall
 * back to fingerprint inference"; malformed is a typed reject that means "this peer said something about
 * association identity that cannot be read". A bare flag line (`a=tls-id`, no value) is malformed with an
 * empty value — the grammar requires at least 20 characters.
 */
@InternalSdpApi
public fun SdpSection.tlsId(): TlsIdAttribute {
    val raw =
        firstAttributeValue("tls-id")
            ?: return if (hasFlag("tls-id")) TlsIdAttribute.Malformed("") else TlsIdAttribute.Absent
    return TlsId.fromValue(raw)?.let(TlsIdAttribute::Present) ?: TlsIdAttribute.Malformed(raw)
}

/**
 * Every `a=fingerprint` (RFC 8122 §5) in this section, each split into hash-function + value; an
 * entry that is not two space-separated fields is dropped (null-on-malformed, applied per line).
 */
@InternalSdpApi
public fun SdpSection.fingerprints(): List<Fingerprint> =
    attributeValues("fingerprint").mapNotNull { v ->
        val sp = v.indexOf(' ')
        if (sp <= 0 || sp == v.length - 1) null else Fingerprint(v.substring(0, sp), v.substring(sp + 1))
    }
