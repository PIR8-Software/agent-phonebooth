package com.agentphonebooth.call

import android.telephony.TelephonyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneStateDeduplicatorTest {
    @Test
    fun blankThenNumberedRingingBroadcastProducesOneNumberedEvent() {
        val deduplicator = PhoneStateDeduplicator()

        assertTrue(
            deduplicator.onBroadcast(
                TelephonyManager.CALL_STATE_RINGING,
                null,
            ).isEmpty()
        )
        val numbered = deduplicator.onBroadcast(
            TelephonyManager.CALL_STATE_RINGING,
            "15551234567",
        )
        assertEquals(
            listOf(PhoneStateEvent(TelephonyManager.CALL_STATE_RINGING, "15551234567")),
            numbered,
        )
        assertTrue(
            deduplicator.onBroadcast(
                TelephonyManager.CALL_STATE_RINGING,
                "15551234567",
            ).isEmpty()
        )
    }

    @Test
    fun numberedThenBlankRingingBroadcastProducesOneEvent() {
        val deduplicator = PhoneStateDeduplicator()

        val numbered = deduplicator.onBroadcast(
            TelephonyManager.CALL_STATE_RINGING,
            "15551234567",
        )
        assertEquals(1, numbered.size)
        assertTrue(
            deduplicator.onBroadcast(
                TelephonyManager.CALL_STATE_RINGING,
                null,
            ).isEmpty()
        )
    }

    @Test
    fun loneBlankRingingBroadcastIsEmittedOnceAfterFlush() {
        val deduplicator = PhoneStateDeduplicator()

        assertTrue(
            deduplicator.onBroadcast(
                TelephonyManager.CALL_STATE_RINGING,
                null,
            ).isEmpty()
        )
        assertEquals(
            PhoneStateEvent(TelephonyManager.CALL_STATE_RINGING, ""),
            deduplicator.flushPendingRinging(),
        )
        assertEquals(null, deduplicator.flushPendingRinging())
        assertTrue(
            deduplicator.onBroadcast(
                TelephonyManager.CALL_STATE_RINGING,
                "15551234567",
            ).isEmpty()
        )
    }
}
