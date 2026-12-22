package com.ditchoom.webrtc

import com.ditchoom.webrtc.Negotiation.Settled
import com.ditchoom.webrtc.sdp.DescriptionEndpoint.Local
import com.ditchoom.webrtc.sdp.DescriptionEndpoint.Remote
import kotlin.test.Test
import kotlin.test.assertEquals

/** The descriptions a state has, and that a browser's six getters say the same. */
class NegotiationTest {
    private val offer = Description.Offer("o1")
    private val answer = Description.Answer("a1")
    private val next = Description.Offer("o2")
    private val early = Description.ProvisionalAnswer("p2")
    private val last = Description.Answer("a2")
    private val none = BrowserText.None

    private fun text(d: Description) = BrowserText.Of(d.type.sdpType.token, d.sdp)

    @Test
    fun eachStateHasItsDescriptions() {
        val new = Negotiation.Stable(Settled.Nothing)
        val ours = new.after(Local, offer).after(Remote, answer)
        val settled = Settled.Exchange(offer, answer, Local)
        assertEquals(Negotiation.Stable(settled), ours)
        assertEquals(listOf(offer, answer), listOf(settled.local, settled.remote))

        val rows =
            mapOf(
                ours to negotiationOf("stable", text(offer), text(answer), none, none),
                ours.after(Local, next) to negotiationOf("have-local-offer", text(offer), text(answer), text(next), none),
                ours.after(Remote, next) to negotiationOf("have-remote-offer", text(offer), text(answer), none, text(next)),
                ours.after(Local, next).after(Remote, early) to
                    negotiationOf("have-remote-pranswer", text(offer), text(answer), text(next), text(early)),
                ours.after(Remote, next).after(Local, early) to
                    negotiationOf("have-local-pranswer", text(offer), text(answer), text(early), text(next)),
                ours.after(Remote, next).after(Local, early).after(Local, last) to
                    negotiationOf("stable", text(last), text(next), none, none),
                Negotiation.Closed to negotiationOf("closed", text(offer), text(answer), none, none),
            )
        for ((mine, browsers) in rows) assertEquals(mine, browsers)
        val theirs = (ours.after(Remote, next).after(Local, last) as Negotiation.Stable).settled as Settled.Exchange
        assertEquals(listOf(last, next), listOf(theirs.local, theirs.remote))
    }
}
