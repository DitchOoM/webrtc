package com.ditchoom.webrtc.harness

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse

/** This endpoint is a test rig: a call of the stack that answers a failure ends the run, with the failure as its message. */
internal fun <R, F : Failure> Outcome<R, F>.orFail(): R = getOrElse { error("the stack refused a call of the endpoint: $it") }
