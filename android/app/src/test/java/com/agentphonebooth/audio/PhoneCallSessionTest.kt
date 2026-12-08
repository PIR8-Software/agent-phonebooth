package com.agentphonebooth.audio

import com.agentphonebooth.models.WsMessage
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneCallSessionTest {
    private val adapter = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()
        .adapter(WsMessage::class.java)

    @Test
    fun moshiDecodesWholeJsonNumbersInDataMapsAsDoubles() {
        val message = adapter.fromJson(
            """{"type":"play_audio","data":{"audio":"AA","call_session":7}}"""
        )!!
        assertTrue(message.data["call_session"] is Double)
        assertEquals(7.0, message.data["call_session"])
    }

    @Test
    fun wholeJsonNumberSessionsAreAccepted() {
        val message = adapter.fromJson(
            """{"type":"play_audio","data":{"audio":"AA","call_session":7}}"""
        )!!
        assertEquals(7L, PhoneCallSession.parse(message.data["call_session"]))
    }

    @Test
    fun fractionalSessionsAreRejected() {
        assertEquals(0L, PhoneCallSession.parse(7.14))
    }

    @Test
    fun nonPositiveSessionsAreRejected() {
        assertEquals(0L, PhoneCallSession.parse(0))
        assertEquals(0L, PhoneCallSession.parse(-1))
        assertEquals(0L, PhoneCallSession.parse(null))
    }
}
