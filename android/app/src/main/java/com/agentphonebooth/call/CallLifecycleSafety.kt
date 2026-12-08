package com.agentphonebooth.call

import com.agentphonebooth.models.CallState

data class DisconnectGraceToken(
    val callSession: Long,
    val outageGeneration: Long,
)

data class StopTeardownAction(
    val endPhysicalCall: Boolean,
    val callSession: Long,
    val cancelGrace: Boolean,
)

data class AudioFailureAction(
    val emitEvent: Boolean,
    val endPhysicalCall: Boolean,
    val eventSession: Long,
    val advertisedState: CallState,
    val advertisedSession: Long,
)

object DisconnectGracePolicy {
    fun bind(
        callSession: Long,
        state: CallState,
        wsConnected: Boolean,
        outageGeneration: Long,
    ): DisconnectGraceToken? {
        if (wsConnected) return null
        if (state == CallState.IDLE) return null
        if (callSession <= 0L || outageGeneration <= 0L) return null
        return DisconnectGraceToken(callSession, outageGeneration)
    }

    fun shouldHangup(
        token: DisconnectGraceToken,
        currentCallSession: Long,
        currentState: CallState,
        wsConnected: Boolean,
        scheduled: DisconnectGraceToken?,
    ): Boolean {
        if (scheduled == null) return false
        if (wsConnected) return false
        if (currentState == CallState.IDLE || currentCallSession <= 0L) return false
        if (token.callSession != currentCallSession) return false
        if (token.outageGeneration != scheduled.outageGeneration) return false
        if (token.callSession != scheduled.callSession) return false
        return true
    }
}

object StopTeardownPolicy {
    fun action(callSession: Long, state: CallState): StopTeardownAction {
        val end = callSession > 0L && state != CallState.IDLE
        return StopTeardownAction(
            endPhysicalCall = end,
            callSession = if (end) callSession else 0L,
            cancelGrace = true,
        )
    }
}

object AudioFailureRecovery {
    fun action(
        failedSession: Long,
        advertisedSession: Long,
        advertisedState: CallState,
    ): AudioFailureAction? {
        if (failedSession <= 0L) return null
        if (failedSession != advertisedSession) return null
        if (advertisedState != CallState.ACTIVE) return null
        return AudioFailureAction(
            emitEvent = true,
            endPhysicalCall = true,
            eventSession = failedSession,
            advertisedState = CallState.IDLE,
            advertisedSession = 0L,
        )
    }
}
