package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.crypto.secureRandom
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/** ICE credentials are secrets, so what draws them has to be the platform's cryptographic source itself. */
class IceRandomSourceTest {
    @Test
    fun the_cryptographic_source_is_used_as_it_is() {
        assertSame(secureRandom, streamOf(secureRandom))
    }

    @Test
    fun a_seeded_source_gives_independent_streams_that_replay() {
        fun draws(): List<Long> = Random(7).let { seeded -> List(2) { streamOf(seeded).nextLong() } }
        assertEquals(draws(), draws())
        assertNotEquals(draws()[0], draws()[1])
    }
}
