package com.agentphonebooth.call

import com.agentphonebooth.models.CallState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelephonyCommandPolicyTest {
    @Test
    fun missingIdentityIsRejectedWithNoFallback() {
        assertFalse(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.ANSWER,
                expectedSession = 0L,
                currentGeneration = 7L,
                state = CallState.INCOMING,
            )
        )
        assertFalse(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.REJECT,
                expectedSession = 7L,
                currentGeneration = 0L,
                state = CallState.INCOMING,
            )
        )
        assertFalse(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.END,
                expectedSession = 0L,
                currentGeneration = 0L,
                state = CallState.ACTIVE,
            )
        )
    }

    @Test
    fun delayedCallACommandIsRejectedAfterCallBBegins() {
        assertFalse(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.ANSWER,
                expectedSession = 7L,
                currentGeneration = 8L,
                state = CallState.INCOMING,
            )
        )
        assertFalse(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.END,
                expectedSession = 7L,
                currentGeneration = 8L,
                state = CallState.ACTIVE,
            )
        )
    }

    @Test
    fun legitimateRingingAnswerIsAllowed() {
        assertTrue(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.ANSWER,
                expectedSession = 7L,
                currentGeneration = 7L,
                state = CallState.INCOMING,
            )
        )
    }

    @Test
    fun duplicateRingingAnswerForTheSameGenerationIsAllowed() {
        assertTrue(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.ANSWER,
                expectedSession = 7L,
                currentGeneration = 7L,
                state = CallState.INCOMING,
            )
        )
        assertTrue(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.ANSWER,
                expectedSession = 7L,
                currentGeneration = 7L,
                state = CallState.INCOMING,
            )
        )
    }

    @Test
    fun matchingEndIsAllowedForPreActiveAndActiveCalls() {
        assertTrue(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.END,
                expectedSession = 7L,
                currentGeneration = 7L,
                state = CallState.INCOMING,
            )
        )
        assertTrue(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.END,
                expectedSession = 7L,
                currentGeneration = 7L,
                state = CallState.DIALING,
            )
        )
        assertTrue(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.END,
                expectedSession = 7L,
                currentGeneration = 7L,
                state = CallState.ACTIVE,
            )
        )
    }

    @Test
    fun answerAndRejectAreRejectedOnceTheCallIsNoLongerRinging() {
        assertFalse(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.ANSWER,
                expectedSession = 7L,
                currentGeneration = 7L,
                state = CallState.ACTIVE,
            )
        )
        assertFalse(
            TelephonyCommandPolicy.allow(
                TelephonyCommandPolicy.Command.REJECT,
                expectedSession = 7L,
                currentGeneration = 7L,
                state = CallState.IDLE,
            )
        )
    }
}
