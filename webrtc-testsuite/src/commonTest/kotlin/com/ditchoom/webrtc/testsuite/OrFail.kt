package com.ditchoom.webrtc.testsuite

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import kotlin.test.fail

/** A call that a test makes to get on with the test: its failure fails the test, and says what the call answered. */
internal fun <R, F : Failure> Outcome<R, F>.orFail(): R = getOrElse { fail("the call answered $it") }
