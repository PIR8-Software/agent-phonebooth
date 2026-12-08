package com.agentphonebooth.websocket

import com.agentphonebooth.models.WsMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSocketClientEndpointTest {
    private val listener = object : WebSocketClient.WsEventListener {
        override fun onConnected() = Unit
        override fun onDisconnected() = Unit
        override fun onMessage(message: WsMessage) = Unit
        override fun onError(error: String) = Unit
    }

    private fun allowed(url: String): Boolean =
        WebSocketClient(url, "phone-token", listener).isAllowedEndpoint()

    @Test
    fun cleartextIsLimitedToNetworkSecurityLoopbackHosts() {
        // With ALLOW_CLEARTEXT_REMOTE_WS=true (release-adjacent sim builds), any
        // cleartext host is permitted by design; the loopback-only policy applies
        // to the default build.
        org.junit.Assume.assumeFalse(com.agentphonebooth.BuildConfig.ALLOW_CLEARTEXT_REMOTE_WS)
        assertTrue(allowed("ws://localhost:8765/ws/phone"))
        assertTrue(allowed("ws://127.0.0.1:8765/ws/phone"))
        assertFalse(allowed("ws://[::1]:8765/ws/phone"))
        assertFalse(allowed("ws://192.168.1.20:8765/ws/phone"))
    }

    @Test
    fun secureRemoteEndpointsAreAllowed() {
        assertTrue(allowed("wss://phonebooth.example/ws/phone"))
        assertFalse(allowed("https://phonebooth.example/ws/phone"))
    }
}
