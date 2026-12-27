package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.asXorMappedAddress
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the reader of a shared port sees in a STUN datagram, against the codec that knows all of it. */
class StunPeekTest {
    private val memory = BufferFactory.Default
    private val id = TransactionId(0x01020304u, 0xF5F6F7F8u, 0x090A0B0Cu)
    private val peek = StunPeek()

    private fun message(
        stunClass: StunClass = StunClass.Request,
        method: StunMethod = StunMethod.Binding,
        attributes: StunMessageBuilder.() -> Unit = {},
    ): PlatformBuffer = StunMessageBuilder.of(stunClass, method, id, memory).apply(attributes).encode()

    private fun kindOf(message: ReadBuffer): StunKind = peek.read(message, message.position(), message.remaining())

    @Test
    fun aCheckIsForTheNameBeforeTheColon() {
        for (name in listOf("a", "abcd", "abcdefgh", "abcdefghi", "0123456789abcdef")) {
            val check =
                message {
                    addUInt(IceAttributes.PRIORITY, 7u)
                    addText(StunAttributeType.Username, "$name:theirs")
                    addFingerprint()
                }
            assertEquals(StunKind.Check, kindOf(check))
            StunPeek.ufragWords(name) { a, b, c -> assertEquals(Triple(a, b, c), Triple(peek.userA, peek.userB, peek.userC), name) }
        }
    }

    @Test
    fun namesThatCannotBeOursAreNobodys() {
        for (name in listOf("", ":", ":theirs", "nocolon", "0123456789abcdefg:theirs", "x".repeat(300))) {
            assertEquals(StunKind.Other, kindOf(message { addText(StunAttributeType.Username, name) }), name)
        }
    }

    @Test
    fun theOtherKinds() {
        assertEquals(StunKind.Question, kindOf(message()))
        assertEquals(StunKind.Answer, kindOf(message(StunClass.SuccessResponse)))
        assertEquals(StunKind.Answer, kindOf(message(StunClass.ErrorResponse)))
        assertEquals(StunKind.Indication, kindOf(message(StunClass.Indication)))
        assertEquals(StunKind.Other, kindOf(message(method = StunMethod.Allocate)), "nobody gets a relay here")
        assertEquals(0x01020304F5F6F7F8L to 0x090A0B0CL, peek.idA to peek.idB)
    }

    /** CHANGE-REQUEST (RFC 5780) asks for an answer from elsewhere, and MESSAGE-INTEGRITY for one that is signed. */
    @Test
    fun aQuestionThatAsksForMoreIsNotAnswered() {
        assertEquals(StunKind.Other, kindOf(message { addUInt(StunAttributeType(0x0003u), 6u) }))
        assertEquals(
            StunKind.Other,
            kindOf(
                message {
                    addMessageIntegrity(
                        memory.allocate(4.bytes).apply {
                            writeInt(1)
                            resetForRead()
                        },
                    )
                },
            ),
        )
        assertEquals(StunKind.Question, kindOf(message { addText(StunAttributeType(0x8022u), "some software") }), "that may be passed over")
    }

    /** Cut anywhere or with any byte changed it is read to its end and not further, whatever comes of it. */
    @Test
    fun nothingThatIsCutOrDamagedIsReadBeyondItsEnd() {
        val whole =
            message {
                addText(StunAttributeType.Username, "abcdefgh:theirs")
                addFingerprint()
            }
        val random = Random(1)
        for (length in 0 until whole.remaining()) assertEquals(StunKind.Other, peek.read(cut(whole, length), 0, length), "$length")
        repeat(20_000) {
            val length = random.nextInt(whole.remaining() + 1)
            val damaged = cut(whole, length)
            if (length > 0) repeat(1 + random.nextInt(3)) { damaged.set(random.nextInt(length), random.nextInt().toByte()) }
            if (length >= 4) damaged.set(3, (length - StunPeek.HEADER).toByte()) // so that more of it is looked at
            peek.read(damaged, 0, length)
        }
    }

    /** A buffer that ends where the datagram does, so a read beyond it throws. */
    private fun cut(
        whole: ReadBuffer,
        length: Int,
    ): PlatformBuffer {
        val part = memory.allocate(maxOf(1, length).bytes)
        for (i in 0 until length) part.writeByte(whole.get(i))
        part.resetForRead()
        return part
    }

    private fun answerTo(
        question: ReadBuffer,
        from: SocketAddress,
    ): PlatformBuffer {
        assertEquals(StunKind.Question, kindOf(question))
        return memory.allocate(StunPeek.LARGEST_ANSWER.bytes).also { StunPeek.answer(peek, from, it) }
    }

    @Test
    fun theAnswerSaysWhereTheQuestionCameFrom() {
        for (text in listOf("203.0.113.7", "2001:db8:1:2:3:4:5:6", "::ffff:203.0.113.7")) {
            for (marked in listOf(false, true)) {
                val from = SocketAddress(IpAddress(text), Port(54_321))
                val answer = answerTo(message { if (marked) addFingerprint() }, from)
                val message = assertIs<StunDecodeResult.Success>(StunMessage.decode(answer)).message
                assertEquals(StunClass.SuccessResponse, message.messageType.stunClass)
                assertEquals(id, message.transactionId)
                assertEquals(
                    PeerKey.of(from).toTransportAddress(),
                    message.firstOrNull(StunAttributeType.XorMappedAddress)?.asXorMappedAddress(id),
                )
                assertEquals(marked, message.verifyFingerprint(), text)
            }
        }
    }

    /** Nobody gains much by asking in another's name: 12 bytes for IPv4 and 24 for IPv6, over the smallest question there is, and less over others. */
    @Test
    fun theAnswerIsHardlyLargerThanTheQuestion() {
        val questions =
            listOf(
                message(),
                message { addFingerprint() },
                message { addText(StunAttributeType(0x8022u), "x".repeat(200)) },
            )
        for (question in questions) {
            val v4 = answerTo(question, SocketAddress(IpAddress("203.0.113.7"), Port(1))).remaining()
            val v6 = answerTo(question, SocketAddress(IpAddress("2001:db8::1"), Port(1))).remaining()
            assertTrue(v4 <= question.remaining() + 12 && v6 <= question.remaining() + 24, "$v4 and $v6 for ${question.remaining()}")
        }
    }

    @Test
    fun aQuestionWhoseFingerprintIsWrongIsNotAnswered() {
        val question = message { addFingerprint() }
        question.set(question.remaining() - 1, (question.get(question.remaining() - 1) + 1).toByte())
        assertEquals(StunKind.Other, kindOf(question))
    }
}
