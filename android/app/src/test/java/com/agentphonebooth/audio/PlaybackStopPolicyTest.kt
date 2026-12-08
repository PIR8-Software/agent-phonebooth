/*
 * SPDX-FileCopyrightText: 2026 PIR8 Software
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.agentphonebooth.audio

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Session- and output-generation binding for playback stop receipts and
 * writer quiescence. JVM sandbox only: no device, call, or physical audibility.
 */
class PlaybackStopPolicyTest {

    // ── Stale session/generation rejection ─────────────

    @Test
    fun stopRequestRequiresCallSessionAndOutputGeneration() {
        assertNotNull(
            PlaybackStopPolicy.stopRejectionReason(
                activeCall = true,
                expectedSession = 0,
                currentSession = 7,
                expectedGeneration = 3,
                currentGeneration = 2,
            )
        )
        assertNotNull(
            PlaybackStopPolicy.stopRejectionReason(
                activeCall = true,
                expectedSession = 7,
                currentSession = 7,
                expectedGeneration = 0,
                currentGeneration = 2,
            )
        )
    }

    @Test
    fun staleSessionStopIsRejected() {
        assertNotNull(
            PlaybackStopPolicy.stopRejectionReason(
                activeCall = true,
                expectedSession = 6,
                currentSession = 7,
                expectedGeneration = 3,
                currentGeneration = 2,
            )
        )
        assertNotNull(
            PlaybackStopPolicy.stopRejectionReason(
                activeCall = false,
                expectedSession = 7,
                currentSession = 7,
                expectedGeneration = 3,
                currentGeneration = 2,
            )
        )
    }

    @Test
    fun staleGenerationStopIsRejectedAndCannotAcknowledgeNewerOutput() {
        assertNotNull(
            PlaybackStopPolicy.stopRejectionReason(
                activeCall = true,
                expectedSession = 7,
                currentSession = 7,
                expectedGeneration = 4,
                currentGeneration = 5,
            )
        )
        // A duplicate of the current generation is an idempotent re-stop.
        assertNull(
            PlaybackStopPolicy.stopRejectionReason(
                activeCall = true,
                expectedSession = 7,
                currentSession = 7,
                expectedGeneration = 5,
                currentGeneration = 5,
            )
        )
        assertNull(
            PlaybackStopPolicy.stopRejectionReason(
                activeCall = true,
                expectedSession = 7,
                currentSession = 7,
                expectedGeneration = 6,
                currentGeneration = 5,
            )
        )
    }

    @Test
    fun stalePlaybackChunkGenerationIsRejected() {
        assertNotNull(PlaybackStopPolicy.chunkRejectionReason(0, 5))
        assertNotNull(PlaybackStopPolicy.chunkRejectionReason(4, 5))
        assertNull(PlaybackStopPolicy.chunkRejectionReason(5, 5))
        assertNull(PlaybackStopPolicy.chunkRejectionReason(6, 5))
    }

    // ── Receipts echo exactly what was acknowledged ────

    @Test
    fun successReceiptEchoesExactSessionAndGeneration() {
        val data = PlaybackStopPolicy.receiptData(
            PlaybackStopOutcome.Stopped(callSession = 7, outputGeneration = 12)
        )
        assertEquals(
            mapOf<String, Any>(
                "call_session" to 7L,
                "output_generation" to 12L,
                "status" to "stopped",
            ),
            data,
        )
    }

    @Test
    fun failedCleanupReceiptIsFailureEvidenceNotSuccess() {
        val data = PlaybackStopPolicy.receiptData(
            PlaybackStopOutcome.CleanupFailed(
                callSession = 7,
                outputGeneration = 12,
                error = "AudioTrack stop failed",
            )
        )
        assertEquals(7L, data["call_session"])
        assertEquals(12L, data["output_generation"])
        assertEquals("failed", data["status"])
        assertEquals("AudioTrack stop failed", data["error"])
    }

    // ── Writer quiescence before ack and replacement ───

    @Test
    fun stopReturnsOnlyAfterWriterCleanupIsQuiescent() = runBlocking {
        val gate = PlaybackWriterGate(joinTimeoutMs = 2_000)
        val started = CompletableDeferred<Unit>()
        val cleanupDone = AtomicBoolean(false)
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            gate.start(scope, onBlocked = { fail(it) }) {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        delay(50) // structured cleanup tail (flush/stop/release)
                        cleanupDone.set(true)
                    }
                }
            }
            started.await()
            val captured = gate.currentWriter()
            assertNotNull("decision must capture the active writer", captured)
            val error = gate.cancelAndJoin(captured!!)
            assertNull(error)
            assertTrue(
                "old writer must be quiescent before playback_stopped can be sent",
                cleanupDone.get(),
            )
            assertTrue(gate.isQuiescent())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelAndJoinTargetsCapturedWriterAndLeavesReplacementIntact() = runBlocking {
        val gate = PlaybackWriterGate(joinTimeoutMs = 2_000)
        val firstStarted = CompletableDeferred<Unit>()
        val firstCleanupDone = AtomicBoolean(false)
        val secondStarted = CompletableDeferred<Unit>()
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            gate.start(scope, onBlocked = { fail(it) }) {
                firstStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        delay(50) // structured cleanup tail (flush/stop/release)
                        firstCleanupDone.set(true)
                    }
                }
            }
            firstStarted.await()
            val captured = gate.currentWriter()
            assertNotNull("decision must capture the active writer", captured)

            // Defect-2 interleave: a replacement is registered after the decision
            // but before cleanup runs.
            val replacement = gate.start(scope, onBlocked = { fail(it) }) {
                secondStarted.complete(Unit)
                awaitCancellation()
            }
            val error = gate.cancelAndJoin(captured!!)
            assertNull(error)
            assertTrue(
                "captured writer (incl. cleanup tail) must be quiescent before playback_stopped",
                firstCleanupDone.get(),
            )
            withTimeout(2_000) { secondStarted.await() }
            assertTrue("replacement writer must survive the stop cleanup", replacement.isActive)
            assertSame(
                "gate slot must keep the replacement writer",
                replacement,
                gate.currentWriter(),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun replacementWriterStartsOnlyAfterOldWriterIsQuiescent() = runBlocking {
        val gate = PlaybackWriterGate(joinTimeoutMs = 2_000)
        val order = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            gate.start(scope, onBlocked = { order.add("blocked:$it") }) {
                firstStarted.complete(Unit)
                try {
                    releaseFirst.await()
                } finally {
                    withContext(NonCancellable) {
                        delay(30)
                        order.add("first-quiescent")
                    }
                }
            }
            firstStarted.await()
            gate.start(scope, onBlocked = { order.add("blocked:$it") }) {
                order.add("second-started")
                secondStarted.complete(Unit)
            }
            delay(50)
            assertFalse(
                "replacement playback must not start before the old writer quiesces",
                secondStarted.isCompleted,
            )
            releaseFirst.complete(Unit)
            withTimeout(2_000) { secondStarted.await() }
            assertEquals(listOf("first-quiescent", "second-started"), order)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun writerThatIgnoresCancellationYieldsJoinFailureEvidence() = runBlocking {
        val gate = PlaybackWriterGate(joinTimeoutMs = 50)
        val started = CompletableDeferred<Unit>()
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            gate.start(scope, onBlocked = { fail(it) }) {
                started.complete(Unit)
                withContext(NonCancellable) { delay(400) } // stuck writer
            }
            started.await()
            val captured = gate.currentWriter()
            assertNotNull("decision must capture the active writer", captured)
            val error = gate.cancelAndJoin(captured!!)
            assertNotNull(
                "bounded join expiry must be failure evidence, never a success ack",
                error,
            )
        } finally {
            scope.cancel()
        }
    }

    // ── Message-ordered stop decision vs later enqueue ─

    @Test
    fun stopDecisionBeforeLaterEnqueueIsHonoredAndClosedQueueRejectsChunks() {
        val state = PlaybackOutputState(queueCapacity = 8)
        val queue = state.begin()

        // Generation-1 chunk enqueued in backend message order.
        val first = state.admit(expectedGeneration = 1, chunk = byteArrayOf(1))
        assertTrue(first is PlaybackOutputState.Admission.Queued)

        // The stop decision is taken in message order, before the later chunk:
        // it must be honoured, not lost to that chunk's generation bump.
        val decision = state.decideStop(
            activeCall = true,
            expectedSession = 7,
            currentSession = 7,
            expectedGeneration = 1,
        )
        assertTrue(
            "an in-order stop decision must be honoured",
            decision is PlaybackOutputState.StopDecision.Accepted,
        )

        // A later-generation chunk arrives after the decision: fresh output is
        // allowed, but it can never enqueue over the closed queue.
        val later = state.admit(expectedGeneration = 2, chunk = byteArrayOf(2))
        assertTrue(later is PlaybackOutputState.Admission.Queued)
        val freshQueue = (later as PlaybackOutputState.Admission.Queued).freshQueue
        assertNotNull("later output must start a fresh queue", freshQueue)
        assertNotSame("later output must never reuse the closed queue", queue, freshQueue)

        // The closed queue accepted nothing after the stop decision.
        val delivered = mutableListOf<PlaybackQueueItem>()
        var next = queue.tryReceive()
        while (next.isSuccess) {
            delivered.add(next.getOrThrow())
            next = queue.tryReceive()
        }
        // close() reports false when the stop decision already closed the queue.
        assertFalse("the stop decision must close the queue", queue.close())
        assertEquals(1, delivered.size)
        assertTrue(delivered[0] is PlaybackQueueItem.Audio)
        assertArrayEquals(byteArrayOf(1), (delivered[0] as PlaybackQueueItem.Audio).pcm)
    }

    @Test
    fun playbackFinishedEchoesExactGeneration() {
        assertEquals(
            mapOf<String, Any>(
                "call_session" to 7L,
                "output_generation" to 5L,
            ),
            PlaybackStopPolicy.playbackFinishedData(7, 5),
        )
    }

    @Test
    fun drainSentinelCarriesGenerationAndStaleCompleteDoesNotFinishReplacement() {
        val state = PlaybackOutputState(queueCapacity = 8)
        val first = state.begin()
        assertTrue(state.admit(4, byteArrayOf(4)) is PlaybackOutputState.Admission.Queued)
        assertFalse("missing generation is not a drain", state.markPlaybackComplete(0))
        assertTrue(state.markPlaybackComplete(4))
        assertTrue(
            state.decideStop(true, 7, 7, 4) is PlaybackOutputState.StopDecision.Accepted,
        )
        assertFalse("null queue drops the sentinel", state.markPlaybackComplete(4))

        val later = state.admit(5, byteArrayOf(5))
        assertTrue(later is PlaybackOutputState.Admission.Queued)
        val fresh = (later as PlaybackOutputState.Admission.Queued).freshQueue
        assertNotNull(fresh)
        assertNotSame(first, fresh)
        assertFalse(
            "stale complete must not enqueue on the replacement queue",
            state.markPlaybackComplete(4),
        )
        assertTrue(state.markPlaybackComplete(5))

        val items = mutableListOf<PlaybackQueueItem>()
        var next = fresh!!.tryReceive()
        while (next.isSuccess) {
            items.add(next.getOrThrow())
            next = fresh.tryReceive()
        }
        assertEquals(2, items.size)
        assertTrue(items[0] is PlaybackQueueItem.Audio)
        assertArrayEquals(byteArrayOf(5), (items[0] as PlaybackQueueItem.Audio).pcm)
        assertTrue(items[1] is PlaybackQueueItem.Drain)
        assertEquals(5L, (items[1] as PlaybackQueueItem.Drain).outputGeneration)
    }
}
