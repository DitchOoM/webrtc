package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.UdpIceNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import kotlin.test.Test

/**
 * The computer's side of `MobilePathOnAPhoneTest`, which runs on a phone or an emulator: `scripts/phone-two-networks.sh` starts both. It does nothing
 * without `WEBRTC_PHONE_PORT`, where it takes signalling, one session after the other; what comes to that port over UDP goes back as it is.
 *
 * Its sessions are at `WEBRTC_PHONE_AT` alone, which the device knows as `WEBRTC_PHONE_SEEN_AS`: an emulator reaches the loopback of its computer at an
 * address of its own. At the computer's other addresses a VPN on it may answer from another one than was asked, which ends consent.
 */
class PeerForAPhone {
    @Test
    fun echoes() {
        val port = System.getenv("WEBRTC_PHONE_PORT")?.toInt() ?: return
        val until = System.nanoTime() + System.getenv("WEBRTC_PHONE_SECONDS").toLong() * 1_000_000_000
        val ended = ConcurrentLinkedQueue<Result<Unit>>()
        val udp = DatagramSocket(port)
        thread(isDaemon = true) {
            val packet = DatagramPacket(ByteArray(2_000), 2_000)
            try {
                while (true) {
                    packet.length = 2_000
                    udp.receive(packet)
                    udp.send(packet)
                }
            } catch (_: SocketException) {
                // closed
            }
        }
        ServerSocket(port).use { door ->
            door.soTimeout = 1_000
            while (System.nanoTime() < until) {
                val socket =
                    try {
                        door.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                thread(isDaemon = true) {
                    val signalling = SignallingBySocket(socket, System.getenv("WEBRTC_PHONE_AT") to System.getenv("WEBRTC_PHONE_SEEN_AS"))
                    ended += runCatching { serve(signalling) }
                }
            }
        }
        udp.close()
        for (session in ended) session.getOrThrow()
    }

    private fun serve(signalling: SignallingBySocket) =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default)
            val at = addressOf(System.getenv("WEBRTC_PHONE_AT"), 0)
            val memory = SharedMemory()
            val webRtc =
                webRtcOver(UdpIceNetwork(), scope, { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(at)) } }) {
                    ownStack {
                        bufferFactory =
                            memory
                    }
                }
            val pc = webRtc.peerConnection().orFail()
            signalling.serve(scope, pc)
            scope.launch { pc.connectionState.collect { println("peer: $it") } }
            coroutineScope {
                for (channel in pc.incomingDataChannels) launch { println("peer: ${channel.echoAll()}") }
            }
            webRtc.close()
            signalling.close()
            scope.cancel()
            memory.assertAllBack()
        }
}
