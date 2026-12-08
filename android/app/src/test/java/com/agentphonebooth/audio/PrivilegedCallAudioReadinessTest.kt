package com.agentphonebooth.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegedCallAudioReadinessTest {
    @Test
    fun readyOnlyWhenCaptureInjectionAndTelephonyRouteAreAvailable() {
        val readiness = PrivilegedCallAudioReadiness.evaluate(
            recordAudioGranted = true,
            captureAudioOutputGranted = true,
            modifyPhoneStateGranted = true,
            telephonyOutputPresent = true
        )

        assertTrue(readiness.ready)
        assertEquals(emptyList<String>(), readiness.blockers)
    }

    @Test
    fun missingPrivilegesAndRouteFailClosedWithActionableBlockers() {
        val readiness = PrivilegedCallAudioReadiness.evaluate(
            recordAudioGranted = false,
            captureAudioOutputGranted = false,
            modifyPhoneStateGranted = false,
            telephonyOutputPresent = false
        )

        assertFalse(readiness.ready)
        assertEquals(
            listOf(
                "RECORD_AUDIO not granted",
                "CAPTURE_AUDIO_OUTPUT not granted",
                "MODIFY_PHONE_STATE not granted",
                "Telephony output route unavailable"
            ),
            readiness.blockers
        )
    }
}
