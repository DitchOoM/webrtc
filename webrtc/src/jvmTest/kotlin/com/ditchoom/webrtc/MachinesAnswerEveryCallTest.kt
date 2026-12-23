package com.ditchoom.webrtc

import com.ditchoom.io.datagram.DatagramMachine
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The compiler asks every machine here what it does with each call of [DatagramMachine], because none of them has a body. One that gets a body
 * is swallowed in silence by the machines that pass calls on by hand (`SessionMachine`, `SecuredSlot`, `VerifiedPeerGate`, `IceGatherer`):
 * when this fails, pass the new call on in each of them and name it here.
 */
class MachinesAnswerEveryCallTest {
    @Test
    fun noCallToAMachineHasABody() =
        assertEquals(
            emptyList(),
            DatagramMachine::class.java.methods
                .filterNot { Modifier.isAbstract(it.modifiers) }
                .map { it.name },
        )
}
