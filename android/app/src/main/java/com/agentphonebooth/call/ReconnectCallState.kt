package com.agentphonebooth.call

import com.agentphonebooth.models.CallState

data class ReconnectCallPayload(
    val state: String,
    val callSession: Long,
    val number: String,
    val name: String,
)

object ReconnectCallState {
    fun payload(
        state: CallState,
        callSession: Long,
        number: String,
        name: String,
    ): ReconnectCallPayload? {
        if (state == CallState.IDLE) {
            return ReconnectCallPayload("idle", 0L, "", "")
        }
        if (callSession <= 0L) return null
        val wireState = when (state) {
            CallState.ACTIVE -> "active"
            CallState.INCOMING -> "incoming"
            CallState.DIALING -> "dialing"
            else -> return null
        }
        return ReconnectCallPayload(
            state = wireState,
            callSession = callSession,
            number = number,
            name = name,
        )
    }
}
