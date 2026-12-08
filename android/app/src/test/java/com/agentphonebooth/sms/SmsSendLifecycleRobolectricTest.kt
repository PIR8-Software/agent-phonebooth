package com.agentphonebooth.sms

import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

/** JVM sandbox only: Handler/Looper timeout. No device or carrier SMS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SmsSendLifecycleRobolectricTest {
    @Test
    fun missingPlatformResultTimesOutOnceThenIgnoresLateResult() {
        val life = SmsSendLifecycle()
        val handler = Handler(Looper.getMainLooper())
        val outcomes = mutableListOf<SmsSendResult>()
        assertTrue(life.start("tok"))
        handler.postDelayed({ outcomes.add(life.timeout("tok")) }, 15_000L)

        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(14_000))
        assertEquals(emptyList<SmsSendResult>(), outcomes)

        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(1_000))
        assertEquals(1, outcomes.size)
        assertTrue(outcomes[0].first)
        assertEquals(SmsSendOutcome.TIMEOUT, outcomes[0].outcome)

        val late = life.platformResult("tok", ok = true)
        assertEquals(false, late.first)
        assertEquals(SmsSendOutcome.TIMEOUT, late.outcome)
    }
}
