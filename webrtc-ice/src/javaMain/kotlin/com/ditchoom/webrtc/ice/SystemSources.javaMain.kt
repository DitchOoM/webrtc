package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpParse
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.network.SystemSources
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProtocolFamily
import java.net.StandardProtocolFamily
import java.nio.channels.DatagramChannel
import java.nio.channels.UnresolvedAddressException
import java.nio.channels.UnsupportedAddressTypeException

@OptIn(InternalSocketApi::class)
internal actual fun systemSources(): SystemSources =
    sourcesOf(sourceTo(FAR_V4, StandardProtocolFamily.INET), sourceTo(FAR_V6, StandardProtocolFamily.INET6))

/** Connecting a UDP socket sends nothing: the system chooses the way, and with it the address. */
private fun sourceTo(
    far: String,
    family: ProtocolFamily,
): IpAddress? =
    try {
        DatagramChannel.open(family).use { probe ->
            probe.connect(InetSocketAddress(far, FAR_PORT))
            val local = (probe.localAddress as InetSocketAddress).address
            val parsed = IpAddress.parse(local.hostAddress.orEmpty().substringBefore('%'))
            if (local.isAnyLocalAddress || parsed !is IpParse.Parsed) null else parsed.address
        }
    } catch (
        @Suppress("SwallowedException") noWay: IOException,
    ) {
        null
    } catch (
        @Suppress("SwallowedException") noSuchFamily: UnsupportedOperationException,
    ) {
        null
    } catch (
        @Suppress("SwallowedException") noSuchFamily: UnsupportedAddressTypeException,
    ) {
        null
    } catch (
        @Suppress("SwallowedException") noWay: UnresolvedAddressException,
    ) {
        null
    }
