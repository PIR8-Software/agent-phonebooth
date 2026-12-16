package com.agentphonebooth.websocket

import com.agentphonebooth.util.Log
import com.agentphonebooth.BuildConfig
import com.agentphonebooth.models.WsMessage
import com.agentphonebooth.audio.PlaybackStopOutcome
import com.agentphonebooth.audio.PlaybackStopPolicy
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit
import java.net.URI

/**
 * WebSocket client that connects to the Agent Phonebooth backend.
 * Handles bidirectional communication: phone events → backend, backend commands → phone.
 */
class WebSocketClient(
    private val url: String,
    private val apiToken: String,
    private val listener: WsEventListener
) {
    companion object {
        private const val TAG = "WsClient"
        internal const val RECONNECT_DELAY_MS = 1000L
        private const val HEARTBEAT_INTERVAL_MS = 30000L
        private const val MAX_RECONNECT_DELAY_MS = 30000L
    }

    interface WsEventListener {
        fun onConnected()
        fun onDisconnected()
        fun onMessage(message: WsMessage)
        fun onError(error: String)
    }

    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val messageAdapter = moshi.adapter(WsMessage::class.java)

    private var client: OkHttpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)  // No read timeout for WebSocket
        .pingInterval(HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var reconnectJob: Job? = null
    private var connectionGeneration = 0L
    private var reconnectAttempt = 0
    private var isConnected = false
    private var shouldReconnect = true

    fun connect() {
        shouldReconnect = true
        if (!scope.isActive) {
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        }
        reconnectJob?.cancel()
        reconnectAttempt = 0
        doConnect(++connectionGeneration)
    }

    fun disconnect() {
        shouldReconnect = false
        connectionGeneration++
        reconnectJob?.cancel()
        webSocket?.close(1000, "Client disconnect")
        webSocket = null
        isConnected = false
        scope.cancel()
    }

    /**
     * Test-only socket boundary. Null in production. When set, [send] still
     * builds the JSON through the real adapter, then returns the override
     * instead of writing a WebSocket. Production call sites never set this.
     */
    @Volatile
    internal var injectedOutgoingJson: ((String) -> Boolean)? = null

    fun send(message: WsMessage): Boolean {
        val json = messageAdapter.toJson(message)
        val injected = injectedOutgoingJson
        if (injected != null) {
            return injected(json)
        }
        val accepted = webSocket?.send(json) ?: false
        if (accepted) Log.d(TAG, "Sent: ${message.type}")
        return accepted
    }

    fun sendAudio(audioBase64: String, channel: String = "downlink", callSession: Long = 0) {
        val msg = WsMessage(
            type = "audio_chunk",
            data = mapOf("audio" to audioBase64, "channel" to channel, "call_session" to callSession)
        )
        send(msg)
    }

    fun sendCallState(
        state: String,
        callerNumber: String = "",
        callerName: String = "",
        callSession: Long = 0
    ) {
        val msg = WsMessage(
            type = "call_state",
            data = mapOf(
                "state" to state,
                "caller_number" to callerNumber,
                "caller_name" to callerName,
                "call_session" to callSession
            )
        )
        send(msg)
    }

    fun sendStatusUpdate(battery: Int, signal: Int, wifi: Boolean) {
        val msg = WsMessage(
            type = "status_update",
            data = mapOf(
                "battery_level" to battery,
                "signal_strength" to signal,
                "wifi_connected" to wifi,
                "mms_v1" to true,
            )
        )
        send(msg)
    }

    fun sendHeartbeat() {
        val msg = WsMessage(type = "heartbeat")
        send(msg)
    }

    /**
     * Natural-drain receipt. Returns whether [send] accepted the frame.
     * False means nothing was delivered; the caller must not record success.
     */
    fun sendPlaybackComplete(callSession: Long, outputGeneration: Long): Boolean {
        return send(WsMessage(
            type = "playback_finished",
            data = PlaybackStopPolicy.playbackFinishedData(callSession, outputGeneration),
        ))
    }

    /**
     * Generation-bound playback stop receipt. Echoes the exact session and
     * output generation; [PlaybackStopOutcome.CleanupFailed] carries failure
     * evidence instead of a success status.
     */
    fun sendPlaybackStopped(outcome: PlaybackStopOutcome) {
        send(WsMessage(
            type = "playback_stopped",
            data = PlaybackStopPolicy.receiptData(outcome)
        ))
    }

    private fun doConnect(generation: Long) {
        if (apiToken.isBlank()) {
            shouldReconnect = false
            listener.onError("Phone credential is not configured")
            listener.onDisconnected()
            return
        }
        if (!isAllowedEndpoint()) {
            shouldReconnect = false
            listener.onError("Non-loopback Phonebooth connections require wss://")
            listener.onDisconnected()
            return
        }
        val request = Request.Builder()
            .url(url)
            .apply {
                if (apiToken.isNotBlank()) {
                    header("Authorization", "Bearer $apiToken")
                }
            }
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation != connectionGeneration || !shouldReconnect) {
                    webSocket.close(1000, "Stale connection")
                    return
                }
                Log.i(TAG, "Connected to $url")
                reconnectAttempt = 0
                isConnected = true
                listener.onConnected()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation != connectionGeneration) return
                try {
                    val message = messageAdapter.fromJson(text)
                    if (message != null) {
                        listener.onMessage(message)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse WebSocket message (${text.length} chars)", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // Binary messages not used yet
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "Closing: $code $reason")
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (generation != connectionGeneration) return
                Log.i(TAG, "Disconnected: $code $reason")
                isConnected = false
                listener.onDisconnected()
                maybeReconnect(generation)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (generation != connectionGeneration) return
                Log.e(TAG, "Connection failed: ${t.message}")
                isConnected = false
                listener.onError(t.message ?: "Unknown error")
                listener.onDisconnected()
                maybeReconnect(generation)
            }
        })
    }

    private fun maybeReconnect(generation: Long) {
        if (!shouldReconnect || generation != connectionGeneration) return
        reconnectJob?.cancel()
        val delayMs = minOf(
            RECONNECT_DELAY_MS * (1L shl reconnectAttempt.coerceAtMost(5)),
            MAX_RECONNECT_DELAY_MS,
        )
        reconnectAttempt++
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!shouldReconnect || generation != connectionGeneration) return@launch
            Log.i(TAG, "Reconnecting after ${delayMs}ms...")
            doConnect(++connectionGeneration)
        }
    }

    internal fun isAllowedEndpoint(): Boolean = try {
        val uri = URI(url)
        if (uri.scheme.equals("wss", ignoreCase = true)) {
            true
        } else if (uri.scheme.equals("ws", ignoreCase = true)) {
            uri.host in setOf("127.0.0.1", "localhost") ||
                BuildConfig.ALLOW_CLEARTEXT_REMOTE_WS
        } else {
            false
        }
    } catch (_: Exception) {
        false
    }
}
