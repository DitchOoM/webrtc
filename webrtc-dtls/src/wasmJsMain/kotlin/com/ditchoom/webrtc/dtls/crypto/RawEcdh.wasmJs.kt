package com.ditchoom.webrtc.dtls.crypto

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.crypto.KeyAgreementBlockingOps
import com.ditchoom.buffer.crypto.KeyAgreementPrivateKey
import com.ditchoom.buffer.crypto.KeyAgreementPublicKey
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

// Node's crypto answers at once, so the suspending call returns without suspending. A browser has its own RTCPeerConnection and does not
// come here.
internal actual fun rawEcdhPremaster(
    ops: KeyAgreementBlockingOps,
    privateKey: KeyAgreementPrivateKey,
    peerPublicKey: KeyAgreementPublicKey,
): PlatformBuffer {
    val value =
        suspend { ops.deriveTlsPremasterSecret(privateKey, peerPublicKey) }
            .startCoroutineUninterceptedOrReturn(Continuation(EmptyCoroutineContext) {})
    check(value !== COROUTINE_SUSPENDED) { "premaster secret suspended: no node:crypto" }
    return value as PlatformBuffer
}
