package com.agentphonebooth.audio

import kotlin.math.floor

object PhoneCallSession {
    fun parse(value: Any?): Long {
        val parsed = when (value) {
            is Long -> value
            is Int -> value.toLong()
            is Short -> value.toLong()
            is Double -> wholePositiveLong(value)
            is Float -> wholePositiveLong(value.toDouble())
            is String -> value.toLongOrNull() ?: 0L
            else -> 0L
        }
        return if (parsed > 0L) parsed else 0L
    }

    private fun wholePositiveLong(value: Double): Long {
        if (!value.isFinite() || value != floor(value)) return 0L
        if (value <= 0.0 || value > Long.MAX_VALUE.toDouble()) return 0L
        return value.toLong()
    }
}
