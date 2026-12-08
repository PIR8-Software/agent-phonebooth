package com.agentphonebooth.call

import com.agentphonebooth.models.CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReconnectCallStateTest {
    @Test
    fun activeCallProducesReconnectPayload() {
        val payload = ReconnectCallState.payload(
            state = CallState.ACTIVE,
            callSession = 7L,
            number = "+12025550121",
            name = "Morgan",
        )

        assertEquals("active", payload?.state)
        assertEquals(7L, payload?.callSession)
        assertEquals("+12025550121", payload?.number)
        assertEquals("Morgan", payload?.name)
    }

    @Test
    fun idleCallProducesReconnectPayloadToClearBackendState() {
        val payload = ReconnectCallState.payload(CallState.IDLE, 0L, "", "")

        assertEquals("idle", payload?.state)
        assertEquals(0L, payload?.callSession)
    }

    @Test
    fun activeCallWithoutSessionFailsClosed() {
        assertNull(ReconnectCallState.payload(CallState.ACTIVE, 0L, "", ""))
    }

    @Test
    fun incomingCallWithGenerationProducesReconnectPayload() {
        val payload = ReconnectCallState.payload(
            state = CallState.INCOMING,
            callSession = 7L,
            number = "15551234567",
            name = "Morgan",
        )

        assertEquals("incoming", payload?.state)
        assertEquals(7L, payload?.callSession)
        assertEquals("15551234567", payload?.number)
        assertEquals("Morgan", payload?.name)
    }

    @Test
    fun incomingCallWithoutGenerationFailsClosed() {
        assertNull(ReconnectCallState.payload(CallState.INCOMING, 0L, "15551234567", "Morgan"))
    }
}
