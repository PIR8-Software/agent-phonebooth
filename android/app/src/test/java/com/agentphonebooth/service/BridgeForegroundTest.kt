package com.agentphonebooth.service

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeForegroundTest {
    @Test
    fun typesIncludePhoneCallAndMicrophone() {
        val types = BridgeForeground.TYPES
        assertTrue(types and ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL != 0)
        assertTrue(types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0)
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            types,
        )
    }
}
