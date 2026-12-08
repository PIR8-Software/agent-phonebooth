package com.agentphonebooth.call

data class TerminalCallPayload(
    val state: String,
    val callSession: Long,
)

object CallTerminalState {
    fun payload(activeCallSession: Long): TerminalCallPayload = TerminalCallPayload(
        state = "idle",
        callSession = activeCallSession,
    )
}
