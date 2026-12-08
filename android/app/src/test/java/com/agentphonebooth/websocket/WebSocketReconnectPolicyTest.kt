package com.agentphonebooth.websocket

import org.junit.Assert.assertTrue
import org.junit.Test

class WebSocketReconnectPolicyTest {
    @Test
    fun retryDelayLeavesTimeForSecondAttemptInsideEightSecondGrace() {
        assertTrue(WebSocketClient.RECONNECT_DELAY_MS <= 1_000L)
    }
}
