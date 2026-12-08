/*
 * SPDX-FileCopyrightText: 2026 PIR8 Software
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.agentphonebooth.audio

import android.media.AudioTrack
import android.util.Base64
import com.agentphonebooth.models.CallState
import com.agentphonebooth.models.WsMessage
import com.agentphonebooth.service.BridgePlaybackControl
import com.agentphonebooth.websocket.WebSocketClient
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Executes AudioBridge.playbackLoop, the BridgeService playback control
 * functions, and WebSocketClient.sendPlaybackComplete.
 *
 * A false or thrown receipt send does not advance successful-receipt state.
 * A later sentinel retries. Stop after a rejected send still cleans up and
 * does not count as a successful drain.
 *
 * The sink and websocket socket are injected. This is a host JVM contract,
 * not an emulator, device, speaker, or carrier execution.
 *
 * Receipt waits are armed before the enqueue or drain release that can emit.
 * A receipt that lands before the waiter starts is still the armed index,
 * not a later one. This wait does not change production playback behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlaybackLoopExecutionTest {
    private lateinit var scope: CoroutineScope
    private lateinit var sink: BarrierSink
    private lateinit var client: WebSocketClient
    private lateinit var bridge: AudioBridge
    private val receipts = CopyOnWriteArrayList<String>()
    private val errors = CopyOnWriteArrayList<String>()
    private lateinit var receiptSignals: Channel<Unit>
    private var session = 0L
    private var deliverReceipt: (String) -> Boolean = { true }

    @Before
    fun setUp() {
        receipts.clear()
        errors.clear()
        deliverReceipt = { true }
        if (::receiptSignals.isInitialized) receiptSignals.close()
        receiptSignals = Channel(Channel.UNLIMITED)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        sink = BarrierSink()
        client = WebSocketClient("ws://127.0.0.1:9/ws/phone", "phone-token", silentListener)
        val signals = receiptSignals
        client.injectedOutgoingJson = { json ->
            if (deliverReceipt(json)) {
                receipts.add(json)
                signals.trySend(Unit)
                true
            } else {
                false
            }
        }
        bridge = AudioBridge(client, { sink }, scope, drainTimeoutMs = 80L)
        bridge.setListener(object : AudioBridge.AudioListener {
            override fun onAudioReady() = Unit
            override fun onAudioError(error: String, failedSession: Long) {
                errors.add(error)
            }
        })
        session = bridge.beginCall()
    }

    @After
    fun tearDown() {
        bridge.release()
        scope.cancel()
        if (::receiptSignals.isInitialized) receiptSignals.close()
    }

    @Test(timeout = 15_000)
    fun completionFollowsEveryWrittenChunkIncludingPartialTail() = runBlocking {
        sink.autoDrain = false
        val first = ByteArray(8) { it.toByte() }
        val tail = ByteArray(6) { (it + 20).toByte() }
        sink.firstPartial = 2
        play(first, 5)
        play(tail, 5)
        val beforeReceipt = complete(5)
        withTimeout(3_000) { sink.headPolledBehind.await() }
        val written = sink.writtenBytes()
        assertEquals(first.toList() + tail.toList(), written)
        assertTrue("receipt must wait until the sink head catches the writes", receipts.isEmpty())
        trace("completionFollowsEveryWrittenChunkIncludingPartialTail", "writes_before_receipt", written.size)
        sink.releaseDrain()
        val json = awaitReceipt(beforeReceipt)
        assertEquals(listOf(5L), generations(receipts))
        assertTrue(json.contains("\"playback_finished\""))
        trace("completionFollowsEveryWrittenChunkIncludingPartialTail", "receipt", json)
    }

    @Test(timeout = 15_000)
    fun postStopNullQueueDoesNotFinishThenReplacementDoes() = runBlocking {
        play(pcm(4), 3)
        val beforeFirst = complete(3)
        val first = awaitReceipt(beforeFirst)
        assertEquals(3L, generationOf(first))
        val plan = stop(3)
        val outcome = withTimeout(2_000) { bridge.completeStop(plan) }
        assertEquals("stopped", outcome.status)
        complete(3)
        assertEquals(listOf(3L), generations(receipts))
        sink = BarrierSink()
        play(pcm(4), 4)
        val beforeSecond = complete(4)
        val second = awaitReceipt(beforeSecond)
        assertEquals(listOf(3L, 4L), generations(receipts))
        assertEquals(4L, generationOf(second))
        trace("postStopNullQueueDoesNotFinishThenReplacementDoes", "order", generations(receipts).toString())
    }

    @Test(timeout = 15_000)
    fun emptyAndDuplicateCompletionDoNotProduceSuccess() = runBlocking {
        play(ByteArray(0), 1)
        complete(1)
        play(pcm(4), 2)
        val beforeSecond = complete(2)
        awaitReceipt(beforeSecond)
        complete(2)
        play(pcm(4), 6)
        val beforeSixth = complete(6)
        val second = awaitGeneration(beforeSixth, 6)
        assertEquals(listOf(2L, 6L), generations(receipts))
        assertFalse(generations(receipts).contains(1L))
        assertEquals(6L, generationOf(second))
        trace("emptyAndDuplicateCompletionDoNotProduceSuccess", "generations", generations(receipts).toString())
    }

    @Test(timeout = 15_000)
    fun stopWhileWritingRejectsOldReceiptAndReplacementSucceeds() = runBlocking {
        val stoppedSink = sink
        sink.holdFull = true
        play(pcm(8), 5)
        withTimeout(3_000) { sink.writeEntered.await() }
        val plan = stop(5)
        val outcome = withTimeout(2_000) { bridge.completeStop(plan) }
        assertEquals("stopped", outcome.status)
        complete(5)
        assertTrue(receipts.isEmpty())
        assertTrue(stoppedSink.releaseCount >= 1)
        sink = BarrierSink()
        play(pcm(4), 8)
        val beforeReceipt = complete(8)
        val json = awaitReceipt(beforeReceipt)
        assertEquals(listOf(8L), generations(receipts))
        assertEquals(8L, generationOf(json))
        trace("stopWhileWritingRejectsOldReceiptAndReplacementSucceeds", "receipt", json)
    }

    @Test(timeout = 15_000)
    fun staleSessionAndGenerationDoNotEmit() = runBlocking {
        play(pcm(4), 5)
        BridgePlaybackControl.playbackComplete(
            message(session = 6, generation = 5, type = "playback_complete"),
            CallState.ACTIVE,
            session,
            bridge,
        )
        BridgePlaybackControl.playbackComplete(
            message(session = session, generation = 4, type = "playback_complete"),
            CallState.ACTIVE,
            session,
            bridge,
        )
        val beforeReceipt = complete(5)
        val json = awaitReceipt(beforeReceipt)
        assertEquals(listOf(5L), generations(receipts))
        assertEquals(5L, generationOf(json))
        trace("staleSessionAndGenerationDoNotEmit", "receipt", json)
    }

    @Test(timeout = 15_000)
    fun matchingGenerationIsCarriedThroughControlToReceiptJson() = runBlocking {
        val generation = 9L
        play(pcm(4), generation)
        val beforeReceipt = complete(generation)
        val json = awaitReceipt(beforeReceipt)
        val parsed = JSONObject(json)
        assertEquals("playback_finished", parsed.getString("type"))
        val data = parsed.getJSONObject("data")
        assertEquals(session, data.getLong("call_session"))
        assertEquals(generation, data.getLong("output_generation"))
        trace("matchingGenerationIsCarriedThroughControlToReceiptJson", "receipt", json)
    }

    @Test(timeout = 15_000)
    fun writeFailureAndMissingDrainDoNotCountAsSuccess() = runBlocking {
        sink.failCode = -6
        play(pcm(4), 5)
        withTimeout(3_000) { while (errors.isEmpty()) kotlinx.coroutines.delay(5) }
        assertTrue(errors.any { it.contains("write failed") || it.contains("injection failed") })
        assertTrue(receipts.isEmpty())
        trace("writeFailureAndMissingDrainDoNotCountAsSuccess", "write_error", errors.joinToString())

        tearDown()
        setUp()
        sink.autoDrain = false
        play(pcm(4), 5)
        complete(5)
        withTimeout(3_000) { while (errors.isEmpty()) kotlinx.coroutines.delay(5) }
        assertTrue(errors.any { it.contains("drain timed out") })
        assertTrue(receipts.isEmpty())
        trace("writeFailureAndMissingDrainDoNotCountAsSuccess", "timeout_error", errors.joinToString())
    }

    @Test(timeout = 15_000)
    fun freshLifecyclesRepeatCleanupWithoutCrossTalk() = runBlocking {
        play(pcm(4), 3)
        val beforeFirst = complete(3)
        val first = awaitReceipt(beforeFirst)
        val firstSession = session
        val firstSink = sink
        bridge.release()
        assertTrue(firstSink.releaseCount >= 1)
        scope.cancel()

        setUp()
        play(pcm(4), 3)
        val beforeSecond = complete(3)
        val second = awaitReceipt(beforeSecond)
        assertEquals(firstSession, generationSession(first))
        assertEquals(session, generationSession(second))
        assertEquals(3L, generationOf(first))
        assertEquals(3L, generationOf(second))
        assertEquals(1, receipts.size)
        trace("freshLifecyclesRepeatCleanupWithoutCrossTalk", "sessions", "$firstSession,$session")
    }

    @Test(timeout = 15_000)
    fun falseReceiptDoesNotAdvanceAndLaterSentinelRetries() = runBlocking {
        val firstRejected = CompletableDeferred<Unit>()
        var sends = 0
        deliverReceipt = {
            sends += 1
            if (sends == 1) {
                firstRejected.complete(Unit)
                false
            } else {
                true
            }
        }
        play(pcm(4), 5)
        complete(5)
        withTimeout(3_000) { firstRejected.await() }
        assertTrue(receipts.isEmpty())
        assertTrue(errors.isEmpty())
        val beforeRetry = complete(5)
        val retried = awaitReceipt(beforeRetry)
        assertEquals(5L, generationOf(retried))
        complete(5)
        play(pcm(4), 6)
        val beforeSixth = complete(6)
        awaitGeneration(beforeSixth, 6)
        assertEquals(listOf(5L, 6L), generations(receipts))
        trace("falseReceiptDoesNotAdvanceAndLaterSentinelRetries", "order", generations(receipts).toString())
    }

    @Test(timeout = 15_000)
    fun thrownReceiptDoesNotAdvanceAndLaterSentinelRetries() = runBlocking {
        val firstThrown = CompletableDeferred<Unit>()
        deliverReceipt = {
            if (!firstThrown.isCompleted) {
                firstThrown.complete(Unit)
                throw IllegalStateException("socket send failed")
            }
            true
        }
        play(pcm(4), 5)
        complete(5)
        withTimeout(3_000) { firstThrown.await() }
        assertTrue(receipts.isEmpty())
        assertTrue(errors.isEmpty())
        val beforeRetry = complete(5)
        val retried = awaitReceipt(beforeRetry)
        assertEquals(5L, generationOf(retried))
        complete(5)
        play(pcm(4), 6)
        val beforeSixth = complete(6)
        awaitGeneration(beforeSixth, 6)
        assertEquals(listOf(5L, 6L), generations(receipts))
        assertTrue(errors.isEmpty())
        trace("thrownReceiptDoesNotAdvanceAndLaterSentinelRetries", "order", generations(receipts).toString())
    }

    @Test(timeout = 15_000)
    fun rejectedReceiptThenStopCleansUpWithoutSuccess() = runBlocking {
        val rejected = CompletableDeferred<Unit>()
        deliverReceipt = {
            rejected.complete(Unit)
            false
        }
        play(pcm(4), 5)
        complete(5)
        withTimeout(3_000) { rejected.await() }
        val stoppedSink = sink
        val plan = stop(5)
        val outcome = withTimeout(2_000) { bridge.completeStop(plan) }
        assertEquals("stopped", outcome.status)
        assertTrue(receipts.isEmpty())
        assertTrue(errors.isEmpty())
        assertTrue(stoppedSink.releaseCount >= 1)
        complete(5)
        assertTrue(receipts.isEmpty())
        sink = BarrierSink()
        deliverReceipt = { true }
        play(pcm(4), 8)
        val beforeReceipt = complete(8)
        val json = awaitReceipt(beforeReceipt)
        assertEquals(listOf(8L), generations(receipts))
        assertEquals(8L, generationOf(json))
        trace("rejectedReceiptThenStopCleansUpWithoutSuccess", "receipt", json)
    }

    @Test(timeout = 15_000)
    fun thrownReceiptThenStopCleansUpWithoutSuccess() = runBlocking {
        val thrown = CompletableDeferred<Unit>()
        deliverReceipt = {
            thrown.complete(Unit)
            throw IllegalStateException("socket send failed")
        }
        play(pcm(4), 5)
        complete(5)
        withTimeout(3_000) { thrown.await() }
        val stoppedSink = sink
        val plan = stop(5)
        val outcome = withTimeout(2_000) { bridge.completeStop(plan) }
        assertEquals("stopped", outcome.status)
        assertTrue(receipts.isEmpty())
        assertTrue("a thrown receipt must not fail the call", errors.isEmpty())
        assertTrue(stoppedSink.releaseCount >= 1)
        complete(5)
        assertTrue(receipts.isEmpty())
        sink = BarrierSink()
        deliverReceipt = { true }
        play(pcm(4), 8)
        val beforeReceipt = complete(8)
        val json = awaitReceipt(beforeReceipt)
        assertEquals(listOf(8L), generations(receipts))
        assertEquals(8L, generationOf(json))
        trace("thrownReceiptThenStopCleansUpWithoutSuccess", "receipt", json)
    }

    private fun play(pcm: ByteArray, generation: Long) {
        val errorsBefore = errors.size
        BridgePlaybackControl.playAudio(
            WsMessage(
                type = "play_audio",
                data = mapOf(
                    "audio" to Base64.encodeToString(pcm, Base64.NO_WRAP),
                    "call_session" to session,
                    "output_generation" to generation,
                ),
            ),
            CallState.ACTIVE,
            session,
            bridge,
        ) { errors.add(it) }
        assertEquals(errorsBefore, errors.size)
    }

    /** Snapshot accepted receipts, then enqueue. Callers wait on the returned index. */
    private fun complete(generation: Long): Int {
        val before = receipts.size
        BridgePlaybackControl.playbackComplete(
            message(session, generation, "playback_complete"),
            CallState.ACTIVE,
            session,
            bridge,
        )
        return before
    }

    private fun stop(generation: Long): PlaybackStopPlan.Accepted {
        val plan = BridgePlaybackControl.stopPlan(
            message(session, generation, "stop_audio"),
            CallState.ACTIVE,
            session,
            bridge,
        )
        assertTrue(plan is PlaybackStopPlan.Accepted)
        return plan as PlaybackStopPlan.Accepted
    }

    private fun message(session: Long, generation: Long, type: String) = WsMessage(
        type = type,
        data = mapOf(
            "call_session" to session,
            "output_generation" to generation,
        ),
    )

    private suspend fun awaitReceipt(before: Int): String {
        val json = withTimeout(3_000) {
            while (receipts.size <= before) receiptSignals.receive()
            receipts[before]
        }
        appendReceiptTrace(json)
        return json
    }

    private suspend fun awaitGeneration(before: Int, generation: Long): String {
        val json = withTimeout(3_000) {
            var found = receipts.drop(before).firstOrNull { generationOf(it) == generation }
            while (found == null) {
                receiptSignals.receive()
                found = receipts.drop(before).firstOrNull { generationOf(it) == generation }
            }
            found
        }
        appendReceiptTrace(json)
        return json
    }

    private class BarrierSink : PlaybackSink {
        private val lock = Any()
        private val chunks = ArrayList<ByteArray>()
        private var frames = 0L
        @Volatile var autoDrain = true
        @Volatile var holdFull = false
        @Volatile var failCode: Int? = null
        @Volatile var firstPartial: Int? = null
        @Volatile var head = 0L
        private var partialUsed = false
        val writeEntered = CompletableDeferred<Unit>()
        val headPolledBehind = CompletableDeferred<Unit>()
        override var playState: Int = AudioTrack.PLAYSTATE_PLAYING
        var playCount = 0
        var releaseCount = 0

        override val playbackHeadPosition: Long
            get() {
                val currentFrames = synchronized(lock) { frames }
                if (!autoDrain && currentFrames > 0 && head < currentFrames && !headPolledBehind.isCompleted) {
                    headPolledBehind.complete(Unit)
                }
                return if (autoDrain) currentFrames else head
            }

        fun releaseDrain() {
            head = synchronized(lock) { frames }
        }

        fun writtenBytes(): List<Byte> = synchronized(lock) {
            chunks.flatMap { it.toList() }
        }

        override fun play() {
            playCount += 1
        }

        override fun write(pcm: ByteArray, offset: Int, size: Int, writeMode: Int): Int {
            if (!writeEntered.isCompleted) writeEntered.complete(Unit)
            failCode?.let { return it }
            if (holdFull) return 0
            val give = if (!partialUsed && firstPartial != null) {
                partialUsed = true
                minOf(firstPartial!!, size)
            } else {
                size
            }
            if (give <= 0) return 0
            synchronized(lock) {
                chunks.add(pcm.copyOfRange(offset, offset + give))
                frames += give / 2L
            }
            return give
        }

        override fun pause() = Unit
        override fun flush() = Unit
        override fun stop() = Unit
        override fun release() {
            releaseCount += 1
        }
    }

    companion object {
        private val traceDir = File(
            System.getProperty("playback.loop.trace.dir")
                ?: "build/test-evidence/playback-loop",
        )
        private val traceLock = Any()
        private val silentListener = object : WebSocketClient.WsEventListener {
            override fun onConnected() = Unit
            override fun onDisconnected() = Unit
            override fun onMessage(message: WsMessage) = Unit
            override fun onError(error: String) = Unit
        }

        @JvmStatic
        @BeforeClass
        fun resetTrace() {
            traceDir.mkdirs()
            File(traceDir, "events.jsonl").writeText("")
            File(traceDir, "receipts.jsonl").writeText("")
        }

        private fun generations(raw: List<String>): List<Long> =
            raw.map { generationOf(it) }

        private fun generationOf(json: String): Long =
            JSONObject(json).getJSONObject("data").getLong("output_generation")

        private fun generationSession(json: String): Long =
            JSONObject(json).getJSONObject("data").getLong("call_session")

        private fun appendReceiptTrace(json: String) {
            synchronized(traceLock) {
                File(traceDir, "receipts.jsonl").appendText(json + "\n")
            }
        }

        private fun trace(test: String, event: String, detail: Any) {
            val safe = detail.toString().replace("\\", "\\\\").replace("\"", "\\\"")
            synchronized(traceLock) {
                File(traceDir, "events.jsonl").appendText(
                    "{\"test\":\"$test\",\"event\":\"$event\",\"detail\":\"$safe\"}\n",
                )
            }
        }
    }
}

private fun pcm(n: Int) = ByteArray(n) { (it + 1).toByte() }
