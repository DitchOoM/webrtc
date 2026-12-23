package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.MdnsAdvertisement
import com.ditchoom.webrtc.ice.MdnsAdvertiser
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.ice.MdnsHostName
import com.ditchoom.webrtc.ice.MdnsNameCheck
import com.ditchoom.webrtc.ice.MdnsResolution
import com.ditchoom.webrtc.ice.MdnsResolver
import com.ditchoom.webrtc.stun.IpAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The names of one session. Their endpoint, which has a loop and an end on the network, exists from the first name that is asked for
 * and goes with the session: most sessions never need one.
 */
internal class SessionNames(
    private val scope: CoroutineScope,
    private val network: IceNetwork,
    private val factory: BufferFactory,
) : MdnsResolver,
    MdnsAdvertiser {
    private sealed interface Endpoint {
        data object NotNeededYet : Endpoint

        class Open(
            val mdns: MdnsEndpoint,
        ) : Endpoint
    }

    private val session = CompletableDeferred<NativePeerConnection>()
    private val opening = Mutex()
    private var endpoint: Endpoint = Endpoint.NotNeededYet

    fun belongTo(session: NativePeerConnection) {
        this.session.complete(session)
    }

    private suspend fun open(): MdnsEndpoint =
        opening.withLock {
            when (val e = endpoint) {
                is Endpoint.Open -> e.mdns
                Endpoint.NotNeededYet -> {
                    val life = Job(scope.coroutineContext[Job])
                    // Unconfined: the scope's own thread may be waiting for this end.
                    scope.launch(
                        Dispatchers.Unconfined, // UnseamedEntropy: see above
                        CoroutineStart.UNDISPATCHED,
                    ) {
                        try {
                            session.await().awaitEnd()
                        } finally {
                            life.cancel()
                        }
                    }
                    MdnsEndpoint(scope + life, network, factory = factory).also { endpoint = Endpoint.Open(it) }
                }
            }
        }

    override suspend fun resolve(hostname: String): MdnsResolution = open().resolve(hostname)

    override suspend fun advertise(address: IpAddress): MdnsAdvertisement = open().advertise(address)

    override suspend fun check(name: MdnsHostName): MdnsNameCheck = open().check(name)
}
