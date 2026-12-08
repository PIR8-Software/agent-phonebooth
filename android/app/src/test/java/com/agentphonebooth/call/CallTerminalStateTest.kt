package com.agentphonebooth.call

import org.junit.Assert.assertEquals
import org.junit.Test

class CallTerminalStateTest {
    @Test
    fun completedCallRetainsItsActiveSessionInIdlePayload() {
        val payload = CallTerminalState.payload(29L)

        assertEquals("idle", payload.state)
        assertEquals(29L, payload.callSession)
    }

    @Test
    fun sessionlessTerminalPayloadRemainsSessionless() {
        val payload = CallTerminalState.payload(0L)

        assertEquals("idle", payload.state)
        assertEquals(0L, payload.callSession)
    }
}
