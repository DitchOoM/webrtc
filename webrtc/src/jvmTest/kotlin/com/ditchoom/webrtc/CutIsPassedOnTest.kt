package com.ditchoom.webrtc

import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.webrtc.dtls.DtlsMachine
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.sctp.machine.SctpMachine
import com.ditchoom.webrtc.stun.StunClientMachine
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [DatagramMachine.onCut] has a body that does nothing, so the compiler does not remind a machine that wraps another to pass it on. Every machine
 * of this library either says what it does with it or is one of [ENDS], which have nobody above them.
 */
class CutIsPassedOnTest {
    /** The classes of the module [one] is from. */
    private fun classesBeside(one: Class<*>): List<Class<*>> {
        val from =
            File(
                one.protectionDomain.codeSource.location
                    .toURI(),
            )
        val names =
            if (from.isDirectory) {
                from
                    .walk()
                    .filter { it.extension == "class" }
                    .map { it.relativeTo(from).invariantSeparatorsPath }
                    .toList()
            } else {
                JarFile(from).use { jar ->
                    jar
                        .entries()
                        .asSequence()
                        .map { it.name }
                        .filter { it.endsWith(".class") }
                        .toList()
                }
            }
        return names.filter { it.startsWith("com/ditchoom/webrtc/") }.map {
            Class.forName(it.removeSuffix(".class").replace('/', '.'), false, one.classLoader)
        }
    }

    /**
     * Whether [machine] has only what the compiler puts into every class for an inherited body: a method that calls the interface's own with
     * `invokespecial`, which nothing else does.
     */
    private fun leavesItToTheDefault(machine: Class<*>): Boolean {
        val bytes = checkNotNull(machine.getResourceAsStream("/" + machine.name.replace('.', '/') + ".class")).use { it.readBytes() }
        val inherited = DefaultCalls(bytes).refersTo("onCut") ?: return false
        return (0..bytes.size - 4).any {
            bytes[it] == INVOKESPECIAL &&
                bytes[it + 1] == (inherited shr 8).toByte() &&
                bytes[it + 2] == inherited.toByte() &&
                bytes[it + 3] == RETURN
        }
    }

    /** The constants of a class file (JVMS section 4.4), as far as an interface's method is found with them. */
    private class DefaultCalls(
        bytes: ByteArray,
    ) {
        private val texts = HashMap<Int, String>()
        private val names = HashMap<Int, Int>()
        private val methods = HashMap<Int, Int>()

        init {
            DataInputStream(ByteArrayInputStream(bytes)).run {
                skipBytes(8)
                val count = readUnsignedShort()
                var at = 1
                while (at < count) {
                    when (val tag = readUnsignedByte()) {
                        1 -> texts[at] = readUTF()
                        5, 6 -> skipBytes(8).also { at++ }
                        7, 8, 16, 19, 20 -> skipBytes(2)
                        15 -> skipBytes(3)
                        12 -> names[at] = readUnsignedShort().also { skipBytes(2) }
                        11 -> methods[at] = skipBytes(2).let { readUnsignedShort() }
                        3, 4, 9, 10, 17, 18 -> skipBytes(4)
                        else -> error("a constant of kind $tag")
                    }
                    at++
                }
            }
        }

        /** A value class among the parameters puts a suffix behind the name. */
        fun refersTo(method: String): Int? = methods.entries.firstOrNull { texts[names[it.value]]?.substringBefore('-') == method }?.key
    }

    @Test
    fun everyMachineSaysWhatBecomesOfACutDatagram() {
        val machines =
            listOf(WebRtc::class, DtlsMachine::class, IceMachine::class, SctpMachine::class, StunClientMachine::class)
                .flatMap { classesBeside(it.java) }
                .filter { DatagramMachine::class.java.isAssignableFrom(it) && !it.isInterface }
        assertTrue(machines.size >= ENDS.size + 8, "found only $machines")
        val silent = machines.filter(::leavesItToTheDefault)
        assertEquals(
            ENDS,
            silent
                .map {
                    it.simpleName
                }.toSet(),
            "a machine that wraps another passes onCut on, and one that does not is among the ends",
        )
    }

    private companion object {
        const val INVOKESPECIAL = 0xB7.toByte()
        const val RETURN = 0xB1.toByte()
        val ENDS = setOf("DataChannelMachine", "SctpMachine", "MdnsMachine", "StunClientMachine", "StunServerMachine")
    }
}
