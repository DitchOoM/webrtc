package com.ditchoom.webrtc.harness

import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException

/** Try the bind once more and say what the system answers. A plain per-source-set function, like [readEnv]. */
internal fun bindErrorOf(
    host: String,
    port: Int,
): String =
    try {
        DatagramSocket(InetSocketAddress(host, port)).close()
        "a second attempt succeeded"
    } catch (e: SocketException) {
        e.message ?: e.toString()
    }

internal fun commandOutput(command: String): String =
    ProcessBuilder("sh", "-c", command)
        .redirectErrorStream(true)
        .start()
        .inputStream
        .bufferedReader()
        .readText()
