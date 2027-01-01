package com.ditchoom.webrtc

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.webrtc.ice.localSocket
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * On a device with two real networks, a mobile one and a Wi-Fi: an emulator has both. It switches the Wi-Fi off and on, so it runs only when it is told
 * where its peer is (`scripts/phone-two-networks.sh`), and puts the Wi-Fi and mobile data on at its end.
 */
class MobilePathOnAPhoneTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val manager = instrumentation.targetContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val held = ArrayList<ConnectivityManager.NetworkCallback>()
    private lateinit var peer: InetSocketAddress

    private fun shell(command: String) =
        ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command),
            ).use { it.readBytes().decodeToString() }

    private fun note(text: String) = Log.i("two-networks", text)

    @BeforeTest
    fun aPeerIsNamed() {
        val named = InstrumentationRegistry.getArguments().getString("peer")
        assumeTrue("no peer is named", named != null)
        val (host, port) = checkNotNull(named).split(':')
        peer = InetSocketAddress(host, port.toInt())
    }

    private fun holdMobile() {
        // Android lets go of mobile 30 seconds after Wi-Fi is there, unless somebody asks for it.
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        ConnectivityManager.NetworkCallback().also {
            held += it
            manager.requestNetwork(request, it)
        }
    }

    @AfterTest
    fun wifiIsOnAgain() {
        if (!::peer.isInitialized) return
        for (it in held) manager.unregisterNetworkCallback(it)
        shell("svc wifi enable")
        shell("svc data enable")
    }

    private fun networkOver(transport: Int): Network? =
        manager.allNetworks.firstOrNull { manager.getNetworkCapabilities(it)?.hasTransport(transport) == true }

    private fun addressOf(network: Network): String? =
        manager
            .getLinkProperties(network)
            ?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address }
            ?.hostAddress

    private suspend fun <T : Any> eventually(
        what: String,
        find: () -> T?,
    ): T =
        withTimeout(60.seconds) {
            var found = find()
            while (found == null) {
                delay(50)
                found = find()
            }
            note("$what: $found")
            found
        }

    private suspend fun defaultOver(transport: Int): Pair<Network, String> =
        eventually("the default over transport $transport") {
            manager.activeNetwork
                ?.takeIf { manager.getNetworkCapabilities(it)?.hasTransport(transport) == true }
                ?.let { network -> addressOf(network)?.let { network to it } }
        }

    private class Session(
        val pc: PeerConnection,
        val chat: DataChannel,
        val webRtc: WebRtc,
        private val scope: CoroutineScope,
        private val signalling: SignallingBySocket,
        private val memory: SharedMemory,
    ) {
        /** The local address the data goes over. */
        fun local(): String =
            when (val state = pc.connectionState.value) {
                is PeerConnectionState.Connected ->
                    (state.path as SelectedPath.Known)
                        .pair.local.localSocket.ip
                        .toString()
                else -> "$state"
            }

        suspend fun echo(text: String) {
            chat.send(text).orFail()
            assertEquals(text, chat.nextText())
        }

        suspend fun close() {
            webRtc.close()
            signalling.close()
            scope.cancel()
            memory.assertAllBack()
        }
    }

    private suspend fun connect(): Session {
        val scope = CoroutineScope(Dispatchers.Default)
        val memory = SharedMemory()
        val signalling = SignallingBySocket(Socket(peer.address, peer.port))
        val webRtc = assertIs<WebRtcSupport.Available>(webRtc(scope) { ownStack { bufferFactory = memory } }).webRtc
        val pc = webRtc.peerConnection().orFail()
        scope.launch { pc.connectionState.collect { note("$it") } }
        scope.launch { pc.diagnostics.collect { note("diagnostic: $it") } }
        val chat = pc.createDataChannel(DataChannelConfig(label = "phone")).orFail()
        signalling.serve(scope, pc)
        signalling.send(pc.setLocalDescription().orFail())
        pc.awaitConnected().orFail()
        return Session(pc, chat, webRtc, scope, signalling, memory)
    }

    /** An echo every 200 ms for [time]; how long the longest took. */
    private suspend fun Session.echoesFor(time: Duration): Long {
        var longest = 0L
        val until = System.nanoTime() + time.inWholeNanoseconds
        var n = 0
        while (System.nanoTime() < until) {
            val sent = System.nanoTime()
            withTimeout(20.seconds) { echo("${n++}") }
            longest = maxOf(longest, (System.nanoTime() - sent) / 1_000_000)
            delay(200)
        }
        note("$n echoes, the longest took $longest ms, over ${local()}")
        return longest
    }

    private fun plain(socket: DatagramSocket): String =
        try {
            socket.soTimeout = 1_000
            val question = byteArrayOf(1, 2, 3)
            socket.send(DatagramPacket(question, 3, peer))
            socket.receive(DatagramPacket(ByteArray(10), 10))
            "answered"
        } catch (e: IOException) {
            "$e"
        }

    /**
     * Wi-Fi comes up and becomes the default, and stays it for longer than consent lives. Two plain sockets at the mobile address stand beside the session:
     * one that Android itself binds to the mobile network says whether that still carries, and one with nothing but its address what is lost without it.
     */
    @Test
    fun aPathOverMobileSurvivesWhenWifiBecomesTheDefault() =
        runBlocking {
            withTimeout(300.seconds) {
                holdMobile()
                shell("svc wifi disable")
                val (network, mobile) = defaultOver(NetworkCapabilities.TRANSPORT_CELLULAR)
                val bound = DatagramSocket(InetSocketAddress(InetAddress.getByName(mobile), 0)).also(network::bindSocket)
                val unbound = DatagramSocket(InetSocketAddress(InetAddress.getByName(mobile), 0))
                assertEquals("answered", plain(bound))
                assertEquals("answered", plain(unbound))
                val session = connect()
                session.echoesFor(8.seconds)
                assertEquals(mobile, session.local())
                shell("svc wifi enable")
                defaultOver(NetworkCapabilities.TRANSPORT_WIFI)
                note("beside Wi-Fi, a socket Android bound: ${plain(bound)}, and one it did not: ${plain(unbound)}")
                assumeTrue("the mobile network carries nothing beside Wi-Fi", plain(bound) == "answered")
                val before = TrafficStats.getMobileTxPackets()
                val longest = session.echoesFor(45.seconds)
                val overMobile = TrafficStats.getMobileTxPackets() - before
                note("$overMobile packets left by the mobile network meanwhile")
                assertEquals(mobile, session.local())
                assertTrue(longest < 2_000, "an echo took $longest ms")
                // An emulator answers at either address on either network. That it was this one is only in what the system counted.
                assertTrue(overMobile >= ECHOES_A_SECOND_AT_LEAST * 45, "$overMobile packets left by the mobile network")
                bound.close()
                unbound.close()
                session.close()
            }
        }

    /** The only network there is goes, and comes back with the address it had. To the system it is another network then, and the old socket is of none. */
    @Test
    fun aWifiThatComesBackWithItsAddressCarriesTheSessionAgain() =
        runBlocking {
            withTimeout(300.seconds) {
                shell("svc data disable")
                shell("svc wifi enable")
                val (before, wifi) = defaultOver(NetworkCapabilities.TRANSPORT_WIFI)
                eventually("mobile is gone") { Unit.takeIf { networkOver(NetworkCapabilities.TRANSPORT_CELLULAR) == null } }
                val session = connect()
                session.echoesFor(2.seconds)
                assertEquals(wifi, session.local())
                shell("svc wifi disable")
                eventually("no network") { Unit.takeIf { manager.activeNetwork == null } }
                shell("svc wifi enable")
                val (again, address) = defaultOver(NetworkCapabilities.TRANSPORT_WIFI)
                note("$before had $wifi, $again has $address")
                assumeTrue("the Wi-Fi has another address now", address == wifi)
                session.echoesFor(35.seconds)
                assertEquals(wifi, session.local())
                session.close()
            }
        }

    private companion object {
        /** One goes out every 200 ms and a little more. */
        const val ECHOES_A_SECOND_AT_LEAST = 3
    }
}
