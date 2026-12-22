@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.webrtc.harness

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.allocPointerTo
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.posix.AI_NUMERICHOST
import platform.posix.AI_PASSIVE
import platform.posix.SOCK_DGRAM
import platform.posix.addrinfo
import platform.posix.bind
import platform.posix.close
import platform.posix.errno
import platform.posix.fgets
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.pclose
import platform.posix.popen
import platform.posix.socket
import platform.posix.strerror

/** Try the bind once more and say what the kernel answers. A plain per-source-set function, like [readEnv]. */
internal fun bindErrorOf(
    host: String,
    port: Int,
): String =
    memScoped {
        val hints = alloc<addrinfo>()
        hints.ai_flags = AI_NUMERICHOST or AI_PASSIVE
        hints.ai_socktype = SOCK_DGRAM
        val found = allocPointerTo<addrinfo>()
        if (getaddrinfo(host, port.toString(), hints.ptr, found.ptr) != 0) return "not a numeric address"
        val address = checkNotNull(found.value) { "getaddrinfo answered no address" }.pointed
        val fd = socket(address.ai_family, SOCK_DGRAM, 0)
        val result = bind(fd, address.ai_addr, address.ai_addrlen)
        val error = errno
        close(fd)
        freeaddrinfo(found.value)
        if (result == 0) "a second attempt succeeded" else "errno $error (${strerror(error)?.toKString()})"
    }

internal fun commandOutput(command: String): String {
    val pipe = popen("$command 2>&1", "r") ?: return "could not run it"
    val out = StringBuilder()
    memScoped {
        val line = allocArray<ByteVar>(LINE_BYTES)
        while (true) out.append(fgets(line, LINE_BYTES, pipe)?.toKString() ?: break)
    }
    pclose(pipe)
    return out.toString()
}

private const val LINE_BYTES = 1024
