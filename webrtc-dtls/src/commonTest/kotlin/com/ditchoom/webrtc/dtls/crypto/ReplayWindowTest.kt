package com.ditchoom.webrtc.dtls.crypto

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReplayWindowTest {
    @Test
    fun aNumberIsAcceptedOnceInOrderOrOutOfOrder() {
        val w = ReplayWindow()
        assertTrue(w.accept(0))
        assertTrue(w.accept(2))
        assertTrue(w.accept(1), "an earlier number still inside the window is new")
        assertFalse(w.accept(1))
        assertFalse(w.accept(2))
        assertFalse(w.accept(0))
    }

    @Test
    fun aNumberOlderThanTheWindowIsDroppedEvenIfNeverSeen() {
        val w = ReplayWindow()
        assertTrue(w.accept(100))
        assertFalse(w.accept(36), "100 - 36 = 64 is outside a window of 64")
        assertTrue(w.accept(37), "100 - 37 = 63 is the oldest number kept")
        assertFalse(w.accept(37))
    }

    @Test
    fun aJumpPastTheWindowForgetsEverythingBehindIt() {
        val w = ReplayWindow()
        assertTrue(w.accept(5))
        assertTrue(w.accept(1_000))
        assertFalse(w.accept(5))
        assertTrue(w.accept(999))
    }
}
