/*
 * SPDX-FileCopyrightText: 2026 PIR8 Software
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.agentphonebooth.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Removes digitally returned telephony injection from VOICE_DOWNLINK capture.
 *
 * Some telephony HALs expose app-injected uplink PCM in the privileged downlink capture. The
 * backend must never receive that reference as caller speech. This class keeps a short bounded
 * history of PCM actually written to the telephony AudioTrack, finds a scaled copy in each capture
 * chunk, and subtracts it while preserving unrelated caller audio.
 */
class CallAudioEchoSuppressor(
    sampleRate: Int = 16000,
    maxReferenceMs: Int = 5000,
    private val minCorrelation: Double = 0.90,
    private val minReferenceRms: Double = 32.0,
) {
    data class Result(
        val pcm: ByteArray,
        val echoDetected: Boolean,
        val correlation: Double,
    )

    private val maxReferenceSamples = sampleRate * maxReferenceMs / 1000
    private var reference = ShortArray(0)

    @Synchronized
    fun noteInjected(pcm: ByteArray) {
        if (pcm.isEmpty() || pcm.size % 2 != 0) return
        val incoming = decode(pcm)
        val keepFromExisting = (maxReferenceSamples - incoming.size).coerceAtLeast(0)
        val existingStart = (reference.size - keepFromExisting).coerceAtLeast(0)
        val incomingStart = (incoming.size - maxReferenceSamples).coerceAtLeast(0)
        val keptExisting = reference.size - existingStart
        val keptIncoming = incoming.size - incomingStart
        reference = ShortArray(keptExisting + keptIncoming).also { combined ->
            reference.copyInto(combined, 0, existingStart)
            incoming.copyInto(combined, keptExisting, incomingStart)
        }
    }

    @Synchronized
    fun processCaptured(pcm: ByteArray): Result {
        if (pcm.isEmpty() || pcm.size % 2 != 0) return Result(pcm, false, 0.0)
        val captured = decode(pcm)
        if (reference.size < captured.size) return Result(pcm, false, 0.0)

        val capturedEnergy = captured.sumOf { it.toDouble() * it }
        if (capturedEnergy == 0.0) return Result(pcm, false, 0.0)

        // For a strongly repeating, polarity-alternating capture, compare
        // half-cycle differences. This reduces components common to both
        // halves while retaining the echo's phase and amplitude transitions.
        val lag = alternatingLag(captured)
        val captureEvidence = differences(captured, lag)
        val referenceEvidence = differences(reference, lag)
        val evidenceEnergy = captureEvidence.sumOf { it.toDouble() * it }
        val lastOffset = reference.size - captured.size
        val products = if ((lastOffset + 1L) * captureEvidence.size > DIRECT_PRODUCT_LIMIT) {
            windowProducts(referenceEvidence, captureEvidence)
        } else {
            null
        }
        var bestOffset = -1
        var bestCorrelation = 0.0
        var windowEnergy = 0L
        for (index in captureEvidence.indices) windowEnergy += square(referenceEvidence[index])

        for (offset in 0..lastOffset) {
            if (offset > 0) {
                windowEnergy += square(referenceEvidence[offset + captureEvidence.lastIndex]) -
                    square(referenceEvidence[offset - 1])
            }
            if (windowEnergy == 0L) continue
            val dot = products?.get(offset + captureEvidence.lastIndex)
                ?: crossProduct(referenceEvidence, captureEvidence, offset)
            val correlation = abs(dot) / sqrt(evidenceEnergy * windowEnergy)
            // Treat floating-point noise as a tie for equivalent windows.
            if (correlation > bestCorrelation + CORRELATION_TIE) {
                bestCorrelation = correlation
                bestOffset = offset
            }
        }
        if (bestOffset < 0) return Result(pcm, false, 0.0)

        // Preserve the leading-probe gate as a safeguard after selection.
        // It cannot promote an offset over a better full-chunk match.
        var probeDot = 0.0
        var probeCaptureEnergy = 0.0
        var probeReferenceEnergy = 0.0
        for (index in 0 until minOf(captured.size, PROBE_SAMPLES)) {
            val captureValue = captured[index].toDouble()
            val referenceValue = reference[bestOffset + index].toDouble()
            probeDot += captureValue * referenceValue
            probeCaptureEnergy += captureValue * captureValue
            probeReferenceEnergy += referenceValue * referenceValue
        }
        val probeEnergy = probeCaptureEnergy * probeReferenceEnergy
        val probeCorrelation = if (probeEnergy > 0.0) abs(probeDot) / sqrt(probeEnergy) else 0.0
        if (probeCorrelation < minCorrelation) return Result(pcm, false, probeCorrelation)

        // Verify and fit in the time domain before subtracting any samples.
        var dot = 0.0
        var referenceEnergy = 0.0
        for (index in captured.indices) {
            val capturedValue = captured[index].toDouble()
            val referenceValue = reference[bestOffset + index].toDouble()
            dot += capturedValue * referenceValue
            referenceEnergy += referenceValue * referenceValue
        }
        if (referenceEnergy <= 0.0 || capturedEnergy <= 0.0) {
            return Result(pcm, false, 0.0)
        }
        val referenceRms = sqrt(referenceEnergy / captured.size)
        val correlation = abs(dot) / sqrt(capturedEnergy * referenceEnergy)
        if (referenceRms < minReferenceRms || correlation < minCorrelation) {
            return Result(pcm, false, correlation)
        }

        val gain = (dot / referenceEnergy).coerceIn(-MAX_ABS_GAIN, MAX_ABS_GAIN)
        val residual = ShortArray(captured.size) { index ->
            val cleaned = captured[index] - reference[bestOffset + index] * gain
            cleaned.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return Result(encode(residual), true, correlation)
    }

    private fun alternatingLag(samples: ShortArray): Int {
        var previous = 1.0
        var descending = false
        for (lag in 1..minOf(MAX_ALTERNATING_LAG, samples.size / 4)) {
            var dot = 0.0
            var leadingEnergy = 0.0
            var trailingEnergy = 0.0
            for (index in lag until samples.size) {
                val leading = samples[index - lag].toDouble()
                val trailing = samples[index].toDouble()
                dot += leading * trailing
                leadingEnergy += leading * leading
                trailingEnergy += trailing * trailing
            }
            val energy = leadingEnergy * trailingEnergy
            val correlation = if (energy > 0.0) dot / sqrt(energy) else 0.0
            if (descending && correlation >= previous && previous <= -minCorrelation) return lag - 1
            descending = correlation < previous
            previous = correlation
        }
        return 0
    }

    private fun differences(samples: ShortArray, lag: Int): IntArray =
        if (lag == 0) IntArray(samples.size) { samples[it].toInt() }
        else IntArray(samples.size - lag) { samples[it + lag] - samples[it] }

    private fun square(sample: Int): Long = sample.toLong() * sample

    private fun crossProduct(history: IntArray, captured: IntArray, offset: Int): Double {
        var dot = 0.0
        for (index in captured.indices) dot += captured[index].toDouble() * history[offset + index]
        return dot
    }

    // Pack the reference and reversed capture into one complex FFT. Their
    // convolution gives one full-window dot product per eligible offset.
    private fun windowProducts(history: IntArray, captured: IntArray): DoubleArray {
        val length = history.size + captured.size - 1
        val size = Integer.highestOneBit(length - 1) shl 1
        val plan = fftPlan?.takeIf { it.size == size } ?: FftPlan(size).also { fftPlan = it }
        val real = plan.real
        val imaginary = plan.imaginary
        real.fill(0.0)
        imaginary.fill(0.0)
        for (index in history.indices) real[index] = history[index].toDouble()
        for (index in captured.indices) imaginary[index] = captured[captured.lastIndex - index].toDouble()
        plan.transform(inverse = false)
        for (index in 0..size / 2) {
            val mirror = (size - index) and (size - 1)
            val aReal = (real[index] + real[mirror]) * 0.5
            val aImag = (imaginary[index] - imaginary[mirror]) * 0.5
            val bReal = (imaginary[index] + imaginary[mirror]) * 0.5
            val bImag = (real[mirror] - real[index]) * 0.5
            val productReal = aReal * bReal - aImag * bImag
            val productImag = aReal * bImag + aImag * bReal
            real[index] = productReal
            real[mirror] = productReal
            imaginary[index] = productImag
            imaginary[mirror] = -productImag
        }
        plan.transform(inverse = true)
        return real
    }

    private var fftPlan: FftPlan? = null

    private class FftPlan(val size: Int) {
        val real = DoubleArray(size)
        val imaginary = DoubleArray(size)
        private val cosine = DoubleArray(size / 2) { cos(2 * PI * it / size) }
        private val sine = DoubleArray(size / 2) { sin(2 * PI * it / size) }
        private val reversed = IntArray(size) {
            Integer.reverse(it) ushr (32 - Integer.numberOfTrailingZeros(size))
        }

        fun transform(inverse: Boolean) {
            for (index in 0 until size) {
                val other = reversed[index]
                if (other <= index) continue
                val savedReal = real[index]
                val savedImag = imaginary[index]
                real[index] = real[other]
                imaginary[index] = imaginary[other]
                real[other] = savedReal
                imaginary[other] = savedImag
            }
            var width = 2
            val sign = if (inverse) 1 else -1
            while (width <= size) {
                val half = width / 2
                val stride = size / width
                for (start in 0 until size step width) {
                    for (index in 0 until half) {
                        val left = start + index
                        val right = left + half
                        val twiddle = index * stride
                        val cos = cosine[twiddle]
                        val sin = sign * sine[twiddle]
                        val rotatedReal = real[right] * cos - imaginary[right] * sin
                        val rotatedImag = real[right] * sin + imaginary[right] * cos
                        real[right] = real[left] - rotatedReal
                        imaginary[right] = imaginary[left] - rotatedImag
                        real[left] += rotatedReal
                        imaginary[left] += rotatedImag
                    }
                }
                width *= 2
            }
            if (inverse) {
                for (index in 0 until size) real[index] /= size.toDouble()
            }
        }
    }

    @Synchronized
    fun reset() {
        reference = ShortArray(0)
    }

    private fun decode(pcm: ByteArray): ShortArray = ShortArray(pcm.size / 2) { index ->
        val low = pcm[index * 2].toInt() and 0xff
        val high = pcm[index * 2 + 1].toInt()
        ((high shl 8) or low).toShort()
    }

    private fun encode(samples: ShortArray): ByteArray = ByteArray(samples.size * 2).also { pcm ->
        samples.forEachIndexed { index, sample ->
            val value = sample.toInt()
            pcm[index * 2] = (value and 0xff).toByte()
            pcm[index * 2 + 1] = ((value ushr 8) and 0xff).toByte()
        }
    }

    private companion object {
        const val PROBE_SAMPLES = 160
        const val MAX_ALTERNATING_LAG = 160
        const val DIRECT_PRODUCT_LIMIT = 262_144L
        const val CORRELATION_TIE = 1e-12
        const val MAX_ABS_GAIN = 2.0
    }
}
