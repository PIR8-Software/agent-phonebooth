/*
 * SPDX-FileCopyrightText: 2026 PIR8 Software
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.agentphonebooth.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Result of a generation-bound playback stop.
 *
 * [Stopped] is the only success acknowledgement. [CleanupFailed] is explicit
 * failure evidence and must never be reported as success. [Rejected] stale
 * requests are never acknowledged at all.
 */
sealed class PlaybackStopOutcome {
    abstract val callSession: Long
    abstract val outputGeneration: Long
    abstract val status: String
    open val error: String? get() = null

    /** Old writer quiescent and track cleaned up: safe to acknowledge. */
    data class Stopped(
        override val callSession: Long,
        override val outputGeneration: Long,
    ) : PlaybackStopOutcome() {
        override val status: String = "stopped"
    }

    /** Cleanup failed: failure evidence, never a success acknowledgement. */
    data class CleanupFailed(
        override val callSession: Long,
        override val outputGeneration: Long,
        override val error: String,
    ) : PlaybackStopOutcome() {
        override val status: String = "failed"
    }

    /** Stale session/generation request: rejected with no acknowledgement. */
    data class Rejected(
        override val callSession: Long,
        override val outputGeneration: Long,
        override val error: String,
    ) : PlaybackStopOutcome() {
        override val status: String = "rejected"
    }
}

/**
 * Session- and output-generation binding for playback stop receipts.
 * Pure policy: no Android dependencies.
 */
object PlaybackStopPolicy {
    /** Reason to reject a stop_audio request; null when it may proceed. */
    fun stopRejectionReason(
        activeCall: Boolean,
        expectedSession: Long,
        currentSession: Long,
        expectedGeneration: Long,
        currentGeneration: Long,
    ): String? {
        if (expectedSession <= 0 || expectedGeneration <= 0) {
            return "stop_audio missing call session or output generation"
        }
        if (!activeCall || expectedSession != currentSession) {
            return "stale call session"
        }
        if (expectedGeneration < currentGeneration) {
            return "stale output generation"
        }
        return null
    }

    /** Reason to reject a playback chunk's generation; null when it may proceed. */
    fun chunkRejectionReason(
        expectedGeneration: Long,
        currentGeneration: Long,
    ): String? {
        if (expectedGeneration <= 0) return "play_audio missing output generation"
        if (expectedGeneration < currentGeneration) return "stale output generation"
        return null
    }

    /**
     * Wire payload for a playback_stopped receipt. The receipt echoes the exact
     * session and output generation it acknowledged; a failed cleanup carries
     * failure evidence instead of a success status.
     */
    fun receiptData(outcome: PlaybackStopOutcome): Map<String, Any> {
        val data = mutableMapOf<String, Any>(
            "call_session" to outcome.callSession,
            "output_generation" to outcome.outputGeneration,
            "status" to outcome.status,
        )
        outcome.error?.let { if (it.isNotBlank()) data["error"] = it }
        return data
    }

    /**
     * Wire payload for a natural-drain receipt. The generation is the one
     * queued with the sentinel, not whatever output is current when the
     * receipt is sent.
     */
    fun playbackFinishedData(callSession: Long, outputGeneration: Long): Map<String, Any> {
        return mapOf(
            "call_session" to callSession,
            "output_generation" to outputGeneration,
        )
    }
}

/** One playback-queue element. Audio and the drain sentinel are distinct. */
sealed class PlaybackQueueItem {
    data class Audio(val pcm: ByteArray) : PlaybackQueueItem()
    data class Drain(val outputGeneration: Long) : PlaybackQueueItem()
}

/**
 * Message-ordered output state for telephony playback: the monotonic output
 * generation and the bounded chunk queue.
 *
 * [admit] and [decideStop] are non-suspending decisions that must run in
 * backend message order on the WebSocket reader thread, serialized with each
 * other. That confinement makes the stop decision atomic with chunk admission:
 * a stop decision taken before a later chunk is honoured, and a queue closed by
 * a stop decision can never accept later chunks — they start fresh output
 * instead. Pure JVM: no Android dependencies. Callers serialize access
 * (AudioBridge's monitor).
 */
class PlaybackOutputState(private val queueCapacity: Int) {

    /** Outcome of one play_audio chunk admission. */
    sealed class Admission {
        /** Superseded or missing output generation: drop (caller chooses loud/quiet). */
        data class Dropped(val reason: String) : Admission()

        /** Queue unavailable or full: failure evidence, never silent. */
        data class Overflow(val reason: String) : Admission()

        /**
         * Chunk queued. [freshQueue] is non-null exactly when this admission
         * created a fresh queue whose playback writer the caller must start.
         */
        data class Queued(val freshQueue: Channel<PlaybackQueueItem>?) : Admission()
    }

    /** Outcome of one stop_audio decision. */
    sealed class StopDecision {
        /** Output generation superseded and its queue closed: clean up the captured identities. */
        object Accepted : StopDecision()

        /** Stale session/generation request: rejected with no acknowledgement. */
        data class Rejected(val reason: String) : StopDecision()
    }

    private val generation = AtomicLong(0)
    @Volatile private var queue: Channel<PlaybackQueueItem>? = null

    fun currentGeneration(): Long = generation.get()

    /** Call start: reset the output generation and open a fresh queue. */
    fun begin(): Channel<PlaybackQueueItem> {
        generation.set(0)
        val fresh = Channel<PlaybackQueueItem>(queueCapacity)
        queue = fresh
        return fresh
    }

    /** Teardown: close and drop the current queue. */
    fun close() {
        queue?.close()
        queue = null
    }

    /**
     * Queue the natural-drain sentinel behind audio already admitted for
     * [outputGeneration]. A null queue, a missing generation, or a generation
     * that is not the one currently admitted is dropped: a stale complete must
     * not open or finish a replacement queue.
     */
    fun markPlaybackComplete(outputGeneration: Long): Boolean {
        if (outputGeneration <= 0 || outputGeneration != generation.get()) return false
        val target = queue ?: return false
        return target.trySend(PlaybackQueueItem.Drain(outputGeneration)).isSuccess
    }

    /**
     * Admit one chunk in message order: generation policy, monotonic bump, and
     * queue placement. A chunk admitted after a stop decision can only start
     * fresh output ([Queued.freshQueue]); it can never enqueue over the queue
     * that decision closed.
     */
    fun admit(expectedGeneration: Long, chunk: ByteArray): Admission {
        val reason = PlaybackStopPolicy.chunkRejectionReason(expectedGeneration, generation.get())
        if (reason != null) return Admission.Dropped(reason)
        generation.updateAndGet { maxOf(it, expectedGeneration) }
        var fresh: Channel<PlaybackQueueItem>? = null
        var target = queue
        if (target == null) {
            target = Channel(queueCapacity)
            queue = target
            fresh = target
        }
        return if (target.trySend(PlaybackQueueItem.Audio(chunk.copyOf())).isSuccess) {
            Admission.Queued(fresh)
        } else {
            Admission.Overflow("playback queue is unavailable or full")
        }
    }

    /**
     * The message-ordered stop decision: reject stale requests; otherwise
     * supersede the output generation and close the current queue so no later
     * chunk can enqueue over it. The caller must bind cleanup to the writer and
     * track identities it captures when taking this decision.
     */
    fun decideStop(
        activeCall: Boolean,
        expectedSession: Long,
        currentSession: Long,
        expectedGeneration: Long,
    ): StopDecision {
        val reason = PlaybackStopPolicy.stopRejectionReason(
            activeCall,
            expectedSession,
            currentSession,
            expectedGeneration,
            generation.get(),
        )
        if (reason != null) return StopDecision.Rejected(reason)
        generation.updateAndGet { maxOf(it, expectedGeneration) }
        queue?.close()
        queue = null
        return StopDecision.Accepted
    }
}

/**
 * Serializes playback writers so acknowledgement and replacement ordering are
 * provable: a replacement writer starts only after the previous writer is
 * quiescent, and [cancelAndJoin] returns only after the cancelled writer (and
 * its cleanup) has finished or the bounded join failed.
 */
class PlaybackWriterGate(private val joinTimeoutMs: Long) {
    companion object {
        const val DEFAULT_JOIN_TIMEOUT_MS = 500L
    }

    private val lock = Any()
    private var writer: Job? = null

    fun isQuiescent(): Boolean = synchronized(lock) { writer?.isActive != true }

    /** The registered playback writer, for capture at stop-decision time. */
    fun currentWriter(): Job? = synchronized(lock) { writer }

    /**
     * Start the single playback writer. Any previous writer is joined within
     * the bound before the block runs; if it cannot quiesce, the replacement
     * never starts and [onBlocked] reports the failure.
     */
    fun start(
        scope: CoroutineScope,
        onBlocked: (String) -> Unit,
        block: suspend () -> Unit,
    ): Job = synchronized(lock) {
        val previous = writer
        val job = scope.launch {
            if (previous != null && previous.isActive) {
                val joined = withTimeoutOrNull(joinTimeoutMs) { previous.join() } != null
                if (!joined) {
                    onBlocked("previous playback writer did not quiesce within ${joinTimeoutMs}ms")
                    return@launch
                }
            }
            block()
        }
        writer = job
        job
    }

    /**
     * Cancel [captured] — the writer captured at decision time — and join it
     * within the bound. Returns null when that writer (including its cleanup
     * tail) is quiescent, or a failure-evidence message when the bounded join
     * expired. Only the captured job is disturbed: the gate slot is cleared
     * only if it still holds [captured], so a replacement writer registered
     * meanwhile is never cancelled and never dropped from the slot.
     */
    suspend fun cancelAndJoin(captured: Job): String? {
        captured.cancel()
        val joined = withTimeoutOrNull(joinTimeoutMs) { captured.join() } != null
        if (!joined) return "playback writer did not quiesce within ${joinTimeoutMs}ms"
        synchronized(lock) { if (writer === captured) writer = null }
        return null
    }

    /** Fire-and-forget cancellation for teardown paths that cannot await. */
    fun cancel() {
        synchronized(lock) { writer }?.cancel()
    }
}
