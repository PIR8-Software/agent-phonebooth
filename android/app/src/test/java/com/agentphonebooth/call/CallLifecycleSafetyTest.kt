package com.agentphonebooth.call

import com.agentphonebooth.models.CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallLifecycleSafetyTest {
    @Test
    fun idleOrConnectedCallsDoNotBindAGraceTimer() {
        assertNull(
            DisconnectGracePolicy.bind(
                callSession = 7L,
                state = CallState.IDLE,
                wsConnected = false,
                outageGeneration = 1L,
            )
        )
        assertNull(
            DisconnectGracePolicy.bind(
                callSession = 7L,
                state = CallState.ACTIVE,
                wsConnected = true,
                outageGeneration = 1L,
            )
        )
        assertNull(
            DisconnectGracePolicy.bind(
                callSession = 0L,
                state = CallState.ACTIVE,
                wsConnected = false,
                outageGeneration = 1L,
            )
        )
    }

    @Test
    fun disconnectBindsGraceToCallAndOutageGeneration() {
        val token = DisconnectGracePolicy.bind(
            callSession = 7L,
            state = CallState.ACTIVE,
            wsConnected = false,
            outageGeneration = 3L,
        )
        assertNotNull(token)
        assertEquals(7L, token!!.callSession)
        assertEquals(3L, token.outageGeneration)
    }

    @Test
    fun delayedCallATimerDoesNotHangupCallB() {
        val tokenA = DisconnectGraceToken(callSession = 7L, outageGeneration = 1L)
        assertFalse(
            DisconnectGracePolicy.shouldHangup(
                token = tokenA,
                currentCallSession = 8L,
                currentState = CallState.ACTIVE,
                wsConnected = false,
                scheduled = DisconnectGraceToken(callSession = 8L, outageGeneration = 2L),
            )
        )
    }

    @Test
    fun reconnectAndTerminalCancelHangup() {
        val token = DisconnectGraceToken(callSession = 7L, outageGeneration = 1L)
        assertFalse(
            DisconnectGracePolicy.shouldHangup(
                token = token,
                currentCallSession = 7L,
                currentState = CallState.ACTIVE,
                wsConnected = true,
                scheduled = token,
            )
        )
        assertFalse(
            DisconnectGracePolicy.shouldHangup(
                token = token,
                currentCallSession = 0L,
                currentState = CallState.IDLE,
                wsConnected = false,
                scheduled = null,
            )
        )
    }

    @Test
    fun matchingDisconnectedActiveCallHangsUpOnce() {
        val token = DisconnectGraceToken(callSession = 7L, outageGeneration = 4L)
        assertTrue(
            DisconnectGracePolicy.shouldHangup(
                token = token,
                currentCallSession = 7L,
                currentState = CallState.ACTIVE,
                wsConnected = false,
                scheduled = token,
            )
        )
    }

    @Test
    fun stopEndsNonIdleGenerationAndCancelsGrace() {
        val action = StopTeardownPolicy.action(
            callSession = 7L,
            state = CallState.ACTIVE,
        )
        assertTrue(action.endPhysicalCall)
        assertEquals(7L, action.callSession)
        assertTrue(action.cancelGrace)

        val idle = StopTeardownPolicy.action(callSession = 0L, state = CallState.IDLE)
        assertFalse(idle.endPhysicalCall)
        assertTrue(idle.cancelGrace)
    }

    @Test
    fun matchingAudioFailureInvalidatesAdvertisedActiveAndFailsClosed() {
        val action = AudioFailureRecovery.action(
            failedSession = 7L,
            advertisedSession = 7L,
            advertisedState = CallState.ACTIVE,
        )
        assertNotNull(action)
        assertTrue(action!!.emitEvent)
        assertTrue(action.endPhysicalCall)
        assertEquals(7L, action.eventSession)
        assertEquals(CallState.IDLE, action.advertisedState)
        assertEquals(0L, action.advertisedSession)
    }

    @Test
    fun staleAudioFailureDoesNotInvalidateCallB() {
        assertNull(
            AudioFailureRecovery.action(
                failedSession = 7L,
                advertisedSession = 8L,
                advertisedState = CallState.ACTIVE,
            )
        )
    }

    @Test
    fun audioFailureIdleStateIsNotReplayedAsActive() {
        val action = AudioFailureRecovery.action(
            failedSession = 7L,
            advertisedSession = 7L,
            advertisedState = CallState.ACTIVE,
        )!!
        val replay = ReconnectCallState.payload(
            action.advertisedState,
            action.advertisedSession,
            "",
            "",
        )
        assertEquals("idle", replay?.state)
        assertEquals(0L, replay?.callSession)
    }

    @Test
    fun outageGenerationsAreDistinctAcrossRepeatedDisconnects() {
        val first = DisconnectGracePolicy.bind(7L, CallState.ACTIVE, false, 1L)!!
        val second = DisconnectGracePolicy.bind(7L, CallState.ACTIVE, false, 2L)!!
        assertNotEquals(first.outageGeneration, second.outageGeneration)
        assertFalse(
            DisconnectGracePolicy.shouldHangup(
                token = first,
                currentCallSession = 7L,
                currentState = CallState.ACTIVE,
                wsConnected = false,
                scheduled = second,
            )
        )
    }
}
