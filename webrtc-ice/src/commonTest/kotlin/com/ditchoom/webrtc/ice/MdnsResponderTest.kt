package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readUByte
import com.ditchoom.buffer.readUInt
import com.ditchoom.buffer.readUShort
import com.ditchoom.datagramsim.CountingBufferFactory
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The responder half of mDNS (RFC 6762 section 6): we advertise our host candidates as `<uuid>.local` and answer the peer's queries
 * for those names, and only those. The responder is sans-io, so each case hands it the bytes of a query and reads its typed decision:
 * no transport is needed to prove what it says and to whom. The machine that puts these answers on a group end is proven on the
 * virtual net in MdnsEndpointOverVirtualNetTest.
 */
class MdnsResponderTest {
    private val factory = BufferFactory.Default

    private fun respond(
        responder: MdnsResponder,
        name: MdnsHostName,
        qType: Int,
        port: Int = QUERIER_PORT,
    ): MdnsResponse =
        responder.respond(
            MdnsMessage.encodeQuery(listOf(name.value), factory, listOf(qType)),
            TransportAddress(QUERIER_IP, port.toUShort()),
        )

    /** The addresses an answer carries, then its buffer given back. */
    private fun addressOf(response: MdnsResponse): IpAddress? {
        val answer = assertIs<MdnsResponse.Answer>(response)
        return try {
            MdnsMessage.decodeAddress(answer.payload, MdnsMessage.TYPE_A)
        } finally {
            answer.payload.freeIfNeeded()
        }
    }

    @Test
    fun answers_a_one_shot_query_for_a_name_it_advertises() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP)

        assertEquals(
            OUR_IP,
            addressOf(respond(responder, OUR_NAME, MdnsMessage.TYPE_A)),
            "the responder answered with the address we advertised",
        )
    }

    @Test
    fun refuses_a_name_it_does_not_advertise() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP)

        assertEquals(
            MdnsResponse.Silent(MdnsSilenceReason.NotOurs(NOT_OUR_NAME)),
            respond(responder, NOT_OUR_NAME, MdnsMessage.TYPE_A),
            "the refusal is typed, not a silent drop",
        )
    }

    @Test
    fun refuses_a_record_type_it_does_not_hold_for_one_of_its_own_names() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP) // a v4 address, asked for as AAAA

        val refusal = assertIs<MdnsResponse.Silent>(respond(responder, OUR_NAME, MdnsMessage.TYPE_AAAA))
        assertEquals(MdnsSilenceReason.UnsupportedType(MdnsMessage.TYPE_AAAA), refusal.reason)
        assertEquals(OUR_IP, addressOf(respond(responder, OUR_NAME, MdnsMessage.TYPE_A)), "the A query is answered")
    }

    @Test
    fun a_withdrawn_name_stops_being_answered() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP)
        assertEquals(OUR_IP, addressOf(respond(responder, OUR_NAME, MdnsMessage.TYPE_A)), "advertised: answered")

        (responder.withdraw(OUR_NAME) as MdnsWithdrawal.Goodbye).payload.freeIfNeeded()

        assertEquals(MdnsResponse.Silent(MdnsSilenceReason.NotOurs(OUR_NAME)), respond(responder, OUR_NAME, MdnsMessage.TYPE_A))
        responder.advertise(OTHER_NAME, OTHER_IP)
        assertEquals(
            OTHER_IP,
            addressOf(respond(responder, OTHER_NAME, MdnsMessage.TYPE_A)),
            "the responder is alive and answers the other name",
        )
    }

    @Test
    fun a_legacy_response_repeats_the_question_and_carries_the_short_ttl() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP)

        val answer = assertIs<MdnsResponse.Answer>(respond(responder, OUR_NAME, MdnsMessage.TYPE_A))
        assertEquals(MdnsDestination.Unicast(TransportAddress(QUERIER_IP, QUERIER_PORT.toUShort())), answer.destination)
        val payload = answer.payload
        val header = Header.read(payload)
        assertEquals(RESPONSE_FLAGS, header.flags, "QR=1 AA=1: an authoritative response (RFC 6762 section 18.2 and 18.4)")
        assertEquals(1, header.questionCount, "RFC 6762 section 6.7: a legacy response repeats the question")
        assertEquals(1, header.answerCount)
        skipName(payload)
        payload.readUShort() // QTYPE
        payload.readUShort() // QCLASS
        skipName(payload)
        payload.readUShort() // TYPE
        assertEquals(CLASS_IN, payload.readUShort().toInt(), "no cache-flush bit: a legacy resolver has no cache to flush")
        assertEquals(MdnsMessage.LEGACY_TTL_SECONDS, payload.readUInt(), "RFC 6762 section 6.7: 10 seconds")
        payload.freeIfNeeded()
    }

    @Test
    fun a_query_from_the_well_known_port_is_answered_on_the_group() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP)

        val answer = assertIs<MdnsResponse.Answer>(respond(responder, OUR_NAME, MdnsMessage.TYPE_A, port = MDNS_UDP_PORT))
        assertEquals(MdnsDestination.Multicast, answer.destination, "the querier is on 5353, not a one-shot")
        assertEquals(listOf(OUR_NAME), answer.names, "the answer names exactly what it answered for")
        assertEquals(OUR_IP, MdnsMessage.decodeAddress(answer.payload, MdnsMessage.TYPE_A))
        answer.payload.freeIfNeeded()
    }

    @Test
    fun a_datagram_that_is_not_a_query_is_a_named_silence() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP)
        val response =
            MdnsMessage.encodeResponse(
                listOf(MdnsMessage.AnswerRecord(NOT_OUR_NAME.value, OTHER_IP)),
                MdnsMessage.ResponseShape.Shared,
                factory,
            )

        assertEquals(
            MdnsResponse.Silent(MdnsSilenceReason.NotAQuery),
            responder.respond(response, TransportAddress(QUERIER_IP, MDNS_UDP_PORT.toUShort())),
            "a neighbour's response is routine, named as such: never answered, never an error",
        )
        response.freeIfNeeded()
    }

    @Test
    fun the_injected_buffer_factory_allocates_every_response() {
        val counting = CountingBufferFactory(factory)
        val responder = MdnsResponder(counting)
        responder.advertise(OUR_NAME, OUR_IP)
        val before = counting.handedOut

        // the query is built by the test's own factory, so only the response is counted
        assertEquals(OUR_IP, addressOf(respond(responder, OUR_NAME, MdnsMessage.TYPE_A)))

        assertTrue(counting.handedOut > before, "the response rode the caller's factory: a hardwired allocator would show zero")
    }

    @Test
    fun a_minted_name_is_a_uuid_local_and_is_reproducible_from_the_injected_entropy() {
        val minted = MdnsHostName.random(Random(SEED))
        assertTrue(minted.value.endsWith(".local"), "the RFC 8828 section 3.1 shape: <uuid>.local, was ${minted.value}")
        val uuid = minted.value.removeSuffix(".local")
        assertEquals(listOf(8, 4, 4, 4, 12), uuid.split('-').map { it.length }, "an RFC 4122 UUID")
        assertTrue(uuid.all { it in "0123456789abcdef-" }, "lowercase hex, exactly what a browser publishes")
        assertEquals('4', uuid[14], "version 4 (random), RFC 4122 section 4.4")
        assertTrue(uuid[19] in "89ab", "and the 10xx variant")
        assertEquals(minted, MdnsHostName.random(Random(SEED)), "minted from the injected seam, so a fixture can name it")
    }

    /** Withdrawing a name we hold produces the TTL-0 record that retracts it, read off the wire bytes. */
    @Test
    fun withdrawing_a_held_name_produces_a_ttl_zero_retraction() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP)

        val goodbye = assertIs<MdnsWithdrawal.Goodbye>(responder.withdraw(OUR_NAME))
        assertEquals(OUR_NAME, goodbye.name)
        assertEquals(OUR_IP, goodbye.address, "the retraction names the address it is retracting")

        val header = Header.read(goodbye.payload)
        assertEquals(RESPONSE_FLAGS, header.flags, "a goodbye is an authoritative RESPONSE, not a query")
        assertEquals(0, header.questionCount, "unsolicited: there is no question to echo")
        assertEquals(1, header.answerCount)
        skipName(goodbye.payload)
        goodbye.payload.readUShort() // TYPE
        goodbye.payload.readUShort() // CLASS (cache-flush set: it is a shared response)
        assertEquals(0u, goodbye.payload.readUInt(), "TTL 0: anything else leaves the peer resolving a name we stopped honouring")
        goodbye.payload.freeIfNeeded()
    }

    /** Withdrawing a name we never held is a typed nothing, not an empty datagram put on the group. */
    @Test
    fun withdrawing_a_name_we_never_held_retracts_nothing() {
        val responder = MdnsResponder(factory)
        responder.advertise(OUR_NAME, OUR_IP)

        assertEquals(MdnsWithdrawal.NotAdvertised, responder.withdraw(NOT_OUR_NAME))
        assertEquals(setOf(OUR_NAME), responder.advertisedNames, "and it does not disturb what we do hold")
    }

    /** A response header, read positionally: the fields RFC 6762 section 6.7 constrains. */
    private class Header(
        val flags: Int,
        val questionCount: Int,
        val answerCount: Int,
    ) {
        companion object {
            fun read(buffer: ReadBuffer): Header {
                buffer.readUShort() // ID
                val flags = buffer.readUShort().toInt()
                val questions = buffer.readUShort().toInt()
                val answers = buffer.readUShort().toInt()
                buffer.readUShort() // NSCOUNT
                buffer.readUShort() // ARCOUNT
                return Header(flags, questions, answers)
            }
        }
    }

    private fun skipName(buffer: ReadBuffer) {
        while (true) {
            val length = buffer.readUByte().toInt()
            if (length == 0) return
            repeat(length) { buffer.readUByte() }
        }
    }

    private companion object {
        const val SEED = 88L
        val QUERIER_IP: IpAddress = IpAddress.V4(0x0A000009u) // 10.0.0.9
        const val QUERIER_PORT = 41234 // ephemeral: a ONE-SHOT legacy querier (RFC 6762 section 6.7)
        val OUR_NAME = MdnsHostName("a1b2c3d4-0000-4000-8000-000000000001.local")
        val OTHER_NAME = MdnsHostName("a1b2c3d4-0000-4000-8000-000000000002.local")
        val NOT_OUR_NAME = MdnsHostName("somebody-elses.local")
        val OUR_IP: IpAddress = IpAddress.V4(0x0A000001u) // 10.0.0.1
        val OTHER_IP: IpAddress = IpAddress.V4(0x0A00000Au) // 10.0.0.10
        const val RESPONSE_FLAGS = 0x8400
        const val CLASS_IN = 0x0001
    }
}
