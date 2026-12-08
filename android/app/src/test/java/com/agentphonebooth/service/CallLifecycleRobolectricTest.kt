package com.agentphonebooth.service

import android.os.Handler
import android.os.Looper
import com.agentphonebooth.call.DisconnectGraceWatchdog
import com.agentphonebooth.models.CallState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Duration

/** Service-level JVM sandbox: Handler/Looper only. No device, call, or SMS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CallLifecycleRobolectricTest {
    private fun watchdog(hangups: MutableList<Long>): DisconnectGraceWatchdog =
        DisconnectGraceWatchdog(
            handler = Handler(Looper.getMainLooper()),
            delayMs = 8_000L,
            hangup = hangups::add,
        )

    @Test
    fun delayedCallATimerDoesNotEndCallB() {
        val hangups = mutableListOf<Long>()
        val watchdog = watchdog(hangups)

        watchdog.onDisconnected(7L, CallState.ACTIVE)
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(4_000))
        watchdog.onTerminal(7L)
        watchdog.onDisconnected(8L, CallState.ACTIVE)
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(5_000))

        assertEquals(emptyList<Long>(), hangups)

        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(3_000))
        assertEquals(listOf(8L), hangups)
    }

    @Test
    fun repeatedDisconnectReplacesThePendingTimer() {
        val hangups = mutableListOf<Long>()
        val watchdog = watchdog(hangups)

        watchdog.onDisconnected(7L, CallState.ACTIVE)
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(4_000))
        watchdog.onDisconnected(7L, CallState.ACTIVE)
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(4_000))

        assertEquals(emptyList<Long>(), hangups)

        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(4_000))
        assertEquals(listOf(7L), hangups)
    }

    @Test
    fun reconnectAndDestroyCancelPendingHangup() {
        val hangups = mutableListOf<Long>()
        val watchdog = watchdog(hangups)

        watchdog.onDisconnected(7L, CallState.ACTIVE)
        watchdog.onReconnected()
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(8_000))
        assertEquals(emptyList<Long>(), hangups)

        watchdog.onDisconnected(7L, CallState.ACTIVE)
        watchdog.onDestroy()
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(8_000))
        assertEquals(emptyList<Long>(), hangups)
    }

    @Test
    fun stopDuringActiveCallRequestsGenerationBoundHangup() {
        val hangups = mutableListOf<Long>()
        val watchdog = watchdog(hangups)

        watchdog.onDisconnected(7L, CallState.ACTIVE)
        val ended = watchdog.onStop(7L, CallState.ACTIVE)
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(8_000))

        assertTrue(ended)
        assertEquals(listOf(7L), hangups)
    }
}
