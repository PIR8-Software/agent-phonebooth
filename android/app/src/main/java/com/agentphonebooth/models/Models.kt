package com.agentphonebooth.models

import com.squareup.moshi.JsonClass

/**
 * Base WebSocket message between phone and backend.
 */
@JsonClass(generateAdapter = true)
data class WsMessage(
    val type: String,
    val data: Map<String, Any> = emptyMap(),
    val timestamp: String? = null
)

/**
 * Call state enum matching the backend.
 */
enum class CallState {
    IDLE, INCOMING, SCREENING, ACTIVE, ENDING,
    BLOCKED, DIALING, CONNECTING, HUMAN_OVERRIDE;

    companion object {
        fun fromString(s: String): CallState {
            return try {
                valueOf(s.uppercase())
            } catch (e: Exception) {
                IDLE
            }
        }
    }
}

/**
 * Phone status reported to backend.
 */
data class PhoneStatus(
    val batteryLevel: Int = 0,
    val batteryCharging: Boolean = false,
    val signalStrength: Int = 0,
    val wifiConnected: Boolean = false,
    val connected: Boolean = false
)
