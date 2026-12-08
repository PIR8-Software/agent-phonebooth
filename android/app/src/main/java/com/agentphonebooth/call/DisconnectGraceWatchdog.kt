package com.agentphonebooth.call

import android.os.Handler
import com.agentphonebooth.models.CallState
import java.util.concurrent.atomic.AtomicLong

/**
 * Generation-bound disconnect-grace timer. A later call or outage never inherits
 * an earlier timer. Cancelled on reconnect, terminal, stop, and destroy.
 */
class DisconnectGraceWatchdog(
    private val handler: Handler,
    private val delayMs: Long,
    private val hangup: (callSession: Long) -> Unit,
) {
    private val outageCounter = AtomicLong(0)
    @Volatile private var scheduled: DisconnectGraceToken? = null
    private var currentCallSession: Long = 0
    private var currentState: CallState = CallState.IDLE
    private var wsConnected: Boolean = true

    private val runnable = Runnable {
        val token = scheduled ?: return@Runnable
        if (!DisconnectGracePolicy.shouldHangup(
                token = token,
                currentCallSession = currentCallSession,
                currentState = currentState,
                wsConnected = wsConnected,
                scheduled = scheduled,
            )
        ) {
            return@Runnable
        }
        scheduled = null
        hangup(token.callSession)
    }

    fun onDisconnected(callSession: Long, state: CallState) {
        currentCallSession = callSession
        currentState = state
        wsConnected = false
        cancelLocked()
        val token = DisconnectGracePolicy.bind(
            callSession = callSession,
            state = state,
            wsConnected = false,
            outageGeneration = outageCounter.incrementAndGet(),
        ) ?: return
        scheduled = token
        handler.postDelayed(runnable, delayMs)
    }

    fun onReconnected() {
        wsConnected = true
        cancelLocked()
    }

    fun onTerminal(endedSession: Long) {
        if (endedSession == currentCallSession || currentCallSession == 0L) {
            currentCallSession = 0
            currentState = CallState.IDLE
        }
        cancelLocked()
    }

    fun onDestroy() {
        cancelLocked()
        currentCallSession = 0
        currentState = CallState.IDLE
    }

    fun onStop(callSession: Long, state: CallState): Boolean {
        currentCallSession = callSession
        currentState = state
        val action = StopTeardownPolicy.action(callSession, state)
        if (action.cancelGrace) cancelLocked()
        if (action.endPhysicalCall) {
            hangup(action.callSession)
            currentCallSession = 0
            currentState = CallState.IDLE
            return true
        }
        return false
    }

    private fun cancelLocked() {
        handler.removeCallbacks(runnable)
        scheduled = null
    }
}
