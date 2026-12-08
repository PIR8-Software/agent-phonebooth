package com.agentphonebooth.audio

import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioEchoSuppressorTest {
    @Test
    fun backendInjectedPcmReturnedByCaptureIsRemoved() {
        val suppressor = CallAudioEchoSuppressor()
        val injected = pcm16(signalSamples(1600, seed = 17))

        suppressor.noteInjected(injected)
        val result = suppressor.processCaptured(injected)

        assertTrue(result.echoDetected)
        assertTrue(result.correlation > 0.99)
        assertTrue(samples(result.pcm).all { abs(it.toInt()) <= 1 })
    }

    @Test
    fun delayedScaledInjectionIsRemovedWithoutDiscardingCallerAudio() {
        val suppressor = CallAudioEchoSuppressor()
        val reference = signalSamples(3600, seed = 29)
        suppressor.noteInjected(pcm16(reference.copyOfRange(0, 1800)))
        suppressor.noteInjected(pcm16(reference.copyOfRange(1800, 3600)))

        val caller = signalSamples(1600, seed = 91, amplitude = 420)
        val capture = ShortArray(1600) { index ->
            (reference[index + 275] * 0.65 + caller[index]).toInt().toShort()
        }
        val result = suppressor.processCaptured(pcm16(capture))
        val residual = samples(result.pcm)
        val meanAbsoluteError = residual.indices
            .sumOf { abs(residual[it].toInt() - caller[it].toInt()).toLong() }
            .toDouble() / residual.size

        assertTrue(result.echoDetected)
        assertTrue(result.correlation > 0.90)
        assertTrue("caller residual MAE was $meanAbsoluteError", meanAbsoluteError < 35.0)
    }

    @Test
    fun delayedTelephonyReturnBeyondTwoSecondsIsRemoved() {
        val suppressor = CallAudioEchoSuppressor()
        val reference = signalSamples(64000, seed = 53)

        suppressor.noteInjected(pcm16(reference))
        val returnedAfterThreeSeconds = pcm16(reference.copyOfRange(0, 1600))
        val result = suppressor.processCaptured(returnedAfterThreeSeconds)

        assertTrue("three-second delayed injection was not detected", result.echoDetected)
        assertTrue(result.correlation > 0.99)
        assertTrue(samples(result.pcm).all { abs(it.toInt()) <= 1 })
    }

    @Test
    fun unrelatedCallerAudioPassesThroughUnchanged() {
        val suppressor = CallAudioEchoSuppressor()
        suppressor.noteInjected(pcm16(signalSamples(1600, seed = 11)))
        val caller = pcm16(signalSamples(1600, seed = 73))

        val result = suppressor.processCaptured(caller)

        assertFalse(result.echoDetected)
        assertArrayEquals(caller, result.pcm)
    }

    @Test
    fun resetPreventsOldCallAudioFromMatchingANewCall() {
        val suppressor = CallAudioEchoSuppressor()
        val injected = pcm16(signalSamples(1600, seed = 41))
        suppressor.noteInjected(injected)
        suppressor.reset()

        val result = suppressor.processCaptured(injected)

        assertFalse(result.echoDetected)
        assertArrayEquals(injected, result.pcm)
    }

    private fun signalSamples(size: Int, seed: Int, amplitude: Int = 12000): ShortArray {
        var state = seed
        return ShortArray(size) {
            state = state * 1103515245 + 12345
            (((state ushr 16) and 0x7fff) % (amplitude * 2) - amplitude).toShort()
        }
    }

    private fun pcm16(input: ShortArray): ByteArray = ByteArray(input.size * 2).also { bytes ->
        input.forEachIndexed { index, sample ->
            val value = sample.toInt()
            bytes[index * 2] = (value and 0xff).toByte()
            bytes[index * 2 + 1] = ((value ushr 8) and 0xff).toByte()
        }
    }

    private fun samples(input: ByteArray): ShortArray = ShortArray(input.size / 2) { index ->
        val low = input[index * 2].toInt() and 0xff
        val high = input[index * 2 + 1].toInt()
        ((high shl 8) or low).toShort()
    }
}
