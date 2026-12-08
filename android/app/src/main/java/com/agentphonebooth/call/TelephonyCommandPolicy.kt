package com.agentphonebooth.call

import com.agentphonebooth.models.CallState

/** Generation gate for destructive telephony commands. Missing/stale identity never falls back. */
object TelephonyCommandPolicy {
    enum class Command { ANSWER, REJECT, END }

    fun allow(
        command: Command,
        expectedSession: Long,
        currentGeneration: Long,
        state: CallState,
    ): Boolean {
        if (expectedSession <= 0L || currentGeneration <= 0L) return false
        if (expectedSession != currentGeneration) return false
        return when (command) {
            Command.ANSWER, Command.REJECT -> state == CallState.INCOMING
            Command.END -> state == CallState.INCOMING ||
                state == CallState.DIALING ||
                state == CallState.ACTIVE
        }
    }
}
