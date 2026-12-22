@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.ErrorCauseCode
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.SctpChunk
import com.ditchoom.webrtc.sctp.SctpDecodeResult
import com.ditchoom.webrtc.sctp.SctpErrorCause
import com.ditchoom.webrtc.sctp.SctpPacket
import com.ditchoom.webrtc.sctp.SctpPacketBuilder
import com.ditchoom.webrtc.sctp.StreamId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Data in the packet of the COOKIE ECHO (RFC 9260 section 5.1), one packet at a time. */
class DataWithCookieEchoTest {
    private var now = Instant.fromEpochSeconds(0)
    private val a = SctpAssociation(SctpConfig(), Random(1))
    private val b = SctpAssociation(SctpConfig(), Random(2))
    private val arrived = ArrayList<List<Int>>()

    private fun List<SctpOutput>.packets(): List<ReadBuffer> =
        filterIsInstance<SctpOutput.Transmit>().map {
            it.packet.position(0)
            it.packet.slice()
        }

    private fun SctpAssociation.take(packet: ReadBuffer): List<ReadBuffer> {
        packet.position(0)
        val outputs = handle(SctpEvent.DatagramReceived(packet.slice()), now)
        for (message in outputs.filterIsInstance<SctpOutput.MessageReceived>()) arrived.add(message.payload.bytes())
        return outputs.packets()
    }

    private fun SctpAssociation.timer(): List<ReadBuffer> = handle(SctpEvent.TimerFired, now).packets()

    private fun SctpAssociation.say(
        size: Int,
        seed: Int,
    ): List<ReadBuffer> =
        handle(SctpEvent.SendMessage(SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary), payload(size, seed)), now).packets()

    private fun chunks(packet: ReadBuffer): List<SctpChunk> {
        packet.position(0)
        return assertIs<SctpDecodeResult.Success>(SctpPacket.decode(packet.slice())).packet.chunks
    }

    private fun names(packet: ReadBuffer): List<String> = chunks(packet).map { it::class.simpleName!! }

    private fun toCookieEchoed(peer: SctpAssociation = b) {
        val init = a.handle(SctpEvent.Associate, now).packets().single()
        assertEquals(emptyList(), a.take(peer.take(init).single()), "the echo waits for what the layer above has to send in this turn")
        assertEquals(SctpAssociationState.CookieEchoed, a.state)
        assertEquals(now, a.nextDeadline(now), "and no longer")
    }

    @Test
    fun whatIsHandedOverInTheSameTurnGoesWithTheEcho() {
        toCookieEchoed()
        assertEquals(emptyList(), a.say(40, 1) + a.say(50, 2))
        val echo = a.timer().single()
        assertEquals(listOf("CookieEcho", "Data", "Data"), names(echo))
        assertEquals(emptyList(), a.say(60, 3), "nothing else before the COOKIE ACK")
        val answers = b.take(echo)
        assertEquals(listOf(payload(40, 1).bytes(), payload(50, 2).bytes()), arrived)
        assertEquals("CookieAck", names(answers.first()).first())
        val after = answers.flatMap { a.take(it) }
        assertEquals(SctpAssociationState.Established, a.state)
        for (packet in after) b.take(packet)
        assertEquals(payload(60, 3).bytes(), arrived.last())
        assertEquals(3, arrived.size)
    }

    @Test
    fun aLostEchoTakesItsDataAlongAgain() {
        toCookieEchoed()
        a.say(40, 1)
        a.timer()
        now = checkNotNull(a.nextDeadline(now))
        val again = a.timer().single()
        assertEquals(listOf("CookieEcho", "Data"), names(again))
        for (answer in b.take(again)) a.take(answer)
        assertEquals(listOf(payload(40, 1).bytes()), arrived)
        assertEquals(SctpAssociationState.Established, a.state)
        assertEquals(null, a.nextDeadline(now)?.takeIf { it <= now }, "acknowledged, and nothing is due")
    }

    /** What went with the lost echo was its one send. The next message is not held up by it. */
    @Test
    fun aMessageThatMayGoOnceDoesNotGoWithTheRepeatedEcho() {
        toCookieEchoed()
        val once = SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary, reliability = Reliability.MaxRetransmits(0))
        a.handle(SctpEvent.SendMessage(once, payload(40, 1)), now)
        a.say(50, 2)
        assertEquals(listOf("CookieEcho", "Data", "Data"), names(a.timer().single()))
        now = checkNotNull(a.nextDeadline(now))
        val again = a.timer().single()
        assertEquals(listOf("CookieEcho", "Data"), names(again))
        val underway = ArrayDeque(b.take(again).map { a to it })
        while (arrived.isEmpty()) {
            while (underway.isNotEmpty()) {
                val (to, packet) = underway.removeFirst()
                underway += to.take(packet).map { (if (to === a) b else a) to it }
            }
            if (arrived.isNotEmpty()) break
            now =
                checkNotNull(listOfNotNull(a.nextDeadline(now), b.nextDeadline(now)).minOrNull(), { "nothing is due, and nothing arrived" })
            underway += a.timer().map { b to it } + b.timer().map { a to it }
        }
        assertEquals(listOf(payload(50, 2).bytes()), arrived)
    }

    @Test
    fun aLostCookieAckDeliversNothingTwice() {
        toCookieEchoed()
        a.say(40, 1)
        b.take(a.timer().single())
        now = checkNotNull(a.nextDeadline(now))
        for (answer in b.take(a.timer().single())) a.take(answer)
        assertEquals(listOf(payload(40, 1).bytes()), arrived)
        assertEquals(SctpAssociationState.Established, a.state)
        assertEquals(0, a.bufferedBytes)
    }

    /** The peer has taken the cookie when it acknowledges or sends data, whatever became of its COOKIE ACK. */
    @Test
    fun aSackOrDataStandsForALostCookieAck() {
        toCookieEchoed()
        a.say(40, 1)
        val answers = b.take(a.timer().single())
        assertEquals(listOf("CookieAck"), names(answers.first()))
        val sack = answers.drop(1).singleOrNull() ?: b.also { now = checkNotNull(it.nextDeadline(now)) }.timer().single()
        assertEquals(listOf("Sack"), names(sack))
        a.take(sack)
        assertEquals(SctpAssociationState.Established, a.state)

        val c = SctpAssociation(SctpConfig(), Random(5))
        val d = SctpAssociation(SctpConfig(), Random(6))
        c.take(d.take(c.handle(SctpEvent.Associate, now).packets().single()).single())
        d.take(c.timer().single())
        c.take(d.say(30, 9).single())
        assertEquals(SctpAssociationState.Established, c.state)
        assertEquals(payload(30, 9).bytes(), arrived.last())
    }

    @Test
    fun whatHasNoRoomBesideTheEchoFollowsTheCookieAckInOrder() {
        toCookieEchoed()
        a.say(40, 1)
        a.say(1_150, 2)
        a.say(40, 3)
        val echo = a.timer().single()
        assertEquals(listOf("CookieEcho", "Data"), names(echo), "nothing overtakes")
        assertTrue(echo.remaining() <= 1_200)
        for (packet in b.take(echo).flatMap { a.take(it) }) b.take(packet)
        assertEquals(listOf(40, 1_150, 40), arrived.map { it.size })
    }

    @Test
    fun anAbortForTheEchoEndsTheAssociation() {
        toCookieEchoed()
        a.say(40, 1)
        val tag = chunksTag(a.timer().single())
        val abort =
            SctpPacketBuilder(
                5000u,
                5000u,
                tag,
            ).add(SctpChunk.Abort(verificationTagReflected = true, causes = emptyList())).encode()
        abort.position(0)
        val outputs = a.handle(SctpEvent.DatagramReceived(abort.slice()), now)
        assertEquals(SctpFailureReason.AbortReceived, outputs.filterIsInstance<SctpOutput.Aborted>().single().reason)
        assertEquals(1, outputs.filterIsInstance<SctpOutput.ReclaimRetained>().size, "the message's memory comes back")
        assertEquals(null, a.nextDeadline(now))
    }

    /** RFC 9260 section 5.2.6: a peer whose cookie is too old. The echo is repeated, with its data, until the attempts are used up. */
    @Test
    fun anErrorForTheEchoIsNoAnswerToIt() {
        toCookieEchoed()
        a.say(40, 1)
        var echo = a.timer().single()
        val outputs = ArrayList<SctpOutput>()
        while (a.state != SctpAssociationState.Closed) {
            val error =
                SctpPacketBuilder(5000u, 5000u, a.localVerificationTag)
                    .add(SctpChunk.Error(listOf(SctpErrorCause.empty(ErrorCauseCode.StaleCookie))))
                    .encode()
            error.position(0)
            assertEquals(emptyList(), a.handle(SctpEvent.DatagramReceived(error.slice()), now).packets())
            now = checkNotNull(a.nextDeadline(now))
            val fired = a.handle(SctpEvent.TimerFired, now)
            outputs += fired
            echo = fired.packets().firstOrNull() ?: break
            assertEquals(listOf("CookieEcho", "Data"), names(echo))
        }
        assertEquals(SctpFailureReason.HandshakeTimeout, outputs.filterIsInstance<SctpOutput.Aborted>().single().reason)
        assertEquals(1, outputs.filterIsInstance<SctpOutput.ReclaimRetained>().size)
    }

    /** The one that answered the INIT is gone, and its successor begins with another tag. What was sent to the first one goes to the second. */
    @Test
    fun aPeerThatBeginsAnewGetsWhatItsPredecessorDidNot() {
        toCookieEchoed(peer = SctpAssociation(SctpConfig(), Random(3)))
        a.say(40, 1)
        a.timer()
        a.say(1_100, 2)
        now += 10.milliseconds
        val init = b.handle(SctpEvent.Associate, now).packets().single()
        assertEquals(emptyList(), b.take(a.take(init).single()))
        val answers = a.take(b.timer().single())
        assertEquals(SctpAssociationState.Established, a.state)
        assertEquals(listOf("CookieAck"), names(answers.first()))
        for (packet in answers) for (answer in b.take(packet)) a.take(answer)
        assertEquals(listOf(payload(40, 1).bytes(), payload(1_100, 2).bytes()), arrived)
        assertEquals(0, a.bufferedBytes)
        assertEquals(SctpAssociationState.Established, b.state)
    }

    /** The INIT came before the peer began itself, so the cookie is for an association the peer does not have. */
    @Test
    fun dataBehindACookieThatIsNotTakenIsNotTakenEither() {
        toCookieEchoed()
        a.say(40, 1)
        val echo = a.timer().single()
        val init = b.handle(SctpEvent.Associate, now).packets().single()
        b.take(a.take(init).single())
        assertEquals(SctpAssociationState.CookieEchoed, b.state)
        assertEquals(emptyList(), b.take(echo))
        assertEquals(emptyList(), arrived.toList())
        assertEquals(SctpAssociationState.CookieEchoed, b.state)
        // It comes when the peer's own cookie has told us which association this is.
        for (packet in b.timer().flatMap { a.take(it) }) b.take(packet)
        assertEquals(listOf(payload(40, 1).bytes()), arrived.toList())
    }

    private fun chunksTag(packet: ReadBuffer) = assertIs<SctpDecodeResult.Success>(SctpPacket.decode(packet.slice())).packet.verificationTag
}
