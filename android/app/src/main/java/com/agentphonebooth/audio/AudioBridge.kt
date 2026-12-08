/*
 * SPDX-FileCopyrightText: 2026 PIR8 Software
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * Privileged capture and telephony-output routing follow techniques demonstrated by
 * BCR and BCP (GPL-3.0-only), copyright Andrew Gunnerson and contributors.
 * See THIRD_PARTY_NOTICES.md for upstream revisions and links.
 */
package com.agentphonebooth.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import com.agentphonebooth.util.Log
import androidx.core.content.ContextCompat
import com.agentphonebooth.websocket.WebSocketClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * A message-ordered playback stop decision plus the exact identities it must
 * clean up. [Accepted] captures the writer job and track at decision time, so
 * bounded cleanup can never target a replacement writer or track. [Rejected]
 * is stale and is never acknowledged. The writer/track handles belong to
 * [AudioBridge.completeStop]; nobody else may touch them.
 */
sealed class PlaybackStopPlan {
    abstract val callSession: Long
    abstract val outputGeneration: Long

    /** Stale session/generation request: rejected with no acknowledgement. */
    data class Rejected(
        override val callSession: Long,
        override val outputGeneration: Long,
        val error: String,
    ) : PlaybackStopPlan()

    /** Accepted stop: clean up exactly [writer] and [track], then report. */
    class Accepted(
        override val callSession: Long,
        override val outputGeneration: Long,
        val writer: Job?,
        val track: PlaybackSink?,
    ) : PlaybackStopPlan()
}

/**
 * Privileged call-audio bridge between the Pixel telephony HAL and the backend.
 *
 * This class intentionally fails closed. It never falls back to the microphone or ordinary speaker
 * path because either fallback could leak room audio or play private agent speech to bystanders.
 */
class AudioBridge internal constructor(
    context: Context?,
    private val webSocketClient: WebSocketClient,
    private val sinkFactory: (() -> PlaybackSink)?,
    private val scope: CoroutineScope,
    private val drainTimeoutMs: Long,
) {
    /** Production constructor. The telephony sink is created on the device path. */
    constructor(context: Context, webSocketClient: WebSocketClient) : this(
        context.applicationContext,
        webSocketClient,
        null,
        CoroutineScope(Dispatchers.IO + SupervisorJob()),
        PLAYBACK_DRAIN_TIMEOUT_MS,
    )

    /**
     * Test-only seam. Runs the real playback loop against an injected sink.
     * Production call sites do not use this constructor, and a null factory
     * still builds a telephony [AudioTrack].
     */
    internal constructor(
        webSocketClient: WebSocketClient,
        sinkFactory: () -> PlaybackSink,
        scope: CoroutineScope,
        drainTimeoutMs: Long = PLAYBACK_DRAIN_TIMEOUT_MS,
    ) : this(null, webSocketClient, sinkFactory, scope, drainTimeoutMs)

    companion object {
        private const val TAG = "AudioBridge"
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val CHUNK_SIZE_MS = 100
        // Two minutes of 100ms chunks: bounded to ~3.84MB, but large enough for one TTS response.
        private const val PLAYBACK_QUEUE_CAPACITY = 1200
        private const val PLAYBACK_DRAIN_TIMEOUT_MS = 10000L
    }

    interface AudioListener {
        fun onAudioReady()
        fun onAudioError(error: String, failedSession: Long)
    }

    private val appContext = context?.applicationContext
    private val sessionCounter = AtomicLong(0)
    private val callActive = AtomicBoolean(false)
    private val activeRecord = AtomicReference<AudioRecord?>(null)
    private val activeTrack = AtomicReference<PlaybackSink?>(null)
    private val echoSuppressor = CallAudioEchoSuppressor(sampleRate = SAMPLE_RATE)
    private val echoSuppressedChunks = AtomicLong(0)

    @Volatile private var captureJob: Job? = null
    private val outputState = PlaybackOutputState(PLAYBACK_QUEUE_CAPACITY)
    private val writerGate = PlaybackWriterGate(PlaybackWriterGate.DEFAULT_JOIN_TIMEOUT_MS)
    @Volatile private var playbackCleanupError: String? = null
    private var listener: AudioListener? = null

    fun setListener(listener: AudioListener) {
        this.listener = listener
    }

    fun readiness(): CallAudioReadiness {
        val telephonyOutputPresent = requireAudioManager()
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
        return PrivilegedCallAudioReadiness.evaluate(
            recordAudioGranted = hasPermission(Manifest.permission.RECORD_AUDIO),
            captureAudioOutputGranted = hasPermission(Manifest.permission.CAPTURE_AUDIO_OUTPUT),
            modifyPhoneStateGranted = hasPermission(Manifest.permission.MODIFY_PHONE_STATE),
            telephonyOutputPresent = telephonyOutputPresent
        )
    }

    private fun requireAudioManager(): AudioManager {
        val ctx = appContext ?: throw IllegalStateException("AudioBridge has no application context")
        return ctx.getSystemService(AudioManager::class.java)
            ?: throw IllegalStateException("AudioManager unavailable")
    }

    private fun hasPermission(permission: String): Boolean {
        val ctx = appContext ?: return false
        return ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED
    }

    /** Open audio for the physical call. Adopt the pre-active generation when provided. */
    @Synchronized
    fun beginCall(adoptSession: Long = 0L): Long {
        closeSessionLocked()
        echoSuppressor.reset()
        echoSuppressedChunks.set(0)
        val session = if (adoptSession > 0L) {
            sessionCounter.set(adoptSession)
            adoptSession
        } else {
            sessionCounter.incrementAndGet()
        }
        playbackCleanupError = null
        val queue = outputState.begin()
        callActive.set(true)
        startPlaybackWriter(session, queue)
        return session
    }

    /** Close both directions immediately at the physical call boundary. */
    @Synchronized
    fun endCall() {
        closeSessionLocked()
    }

    private fun isSessionActive(session: Long): Boolean =
        callActive.get() && sessionCounter.get() == session

    private fun closeSessionLocked() {
        callActive.set(false)
        sessionCounter.incrementAndGet()
        outputState.close()
        captureJob?.cancel()
        captureJob = null
        writerGate.cancel()
        releaseRecord(activeRecord.getAndSet(null))
        releaseTrack(activeTrack.getAndSet(null))
        echoSuppressor.reset()
    }

    /** Capture only the remote party's downlink. No microphone fallback is allowed. */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun startCapture() {
        if (!callActive.get()) {
            reportError("Privileged capture rejected: no active physical call")
            return
        }
        if (captureJob?.isActive == true || activeRecord.get() != null) return

        val session = sessionCounter.get()
        val readiness = readiness()
        if (!readiness.ready) {
            failSession(session, "Privileged call audio unavailable: ${readiness.blockers.joinToString()}")
            return
        }
        val bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (bufferSize <= 0) {
            failSession(session, "Invalid capture buffer size: $bufferSize")
            return
        }

        var pendingRecord: AudioRecord? = null
        try {
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_DOWNLINK,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize * 2
            )
            pendingRecord = record
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("VOICE_DOWNLINK AudioRecord did not initialize")
            }
            if (!isSessionActive(session)) throw CancellationException("Call ended during capture setup")

            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("VOICE_DOWNLINK AudioRecord did not start")
            }
            if (!isSessionActive(session) || !activeRecord.compareAndSet(null, record)) {
                throw CancellationException("Call ended during capture setup")
            }
            pendingRecord = null
            captureJob = scope.launch { captureLoop(record, session) }
            Log.i(TAG, "Privileged downlink capture started (${SAMPLE_RATE}Hz)")
            listener?.onAudioReady()
        } catch (_: CancellationException) {
            releaseRecord(pendingRecord)
        } catch (e: SecurityException) {
            releaseRecord(pendingRecord)
            failSession(session, "Privileged capture permission denied", e)
        } catch (e: Exception) {
            releaseRecord(pendingRecord)
            failSession(session, "Privileged capture failed: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private suspend fun captureLoop(record: AudioRecord, session: Long) {
        val chunkSize = SAMPLE_RATE * CHUNK_SIZE_MS / 1000
        val buffer = ShortArray(chunkSize)
        try {
            while (currentCoroutineContext().isActive && isSessionActive(session)) {
                val read = record.read(buffer, 0, chunkSize)
                if (read < 0) throw IllegalStateException("AudioRecord read failed: $read")
                if (read == 0) continue

                val byteBuffer = ByteArrayOutputStream(read * 2)
                for (index in 0 until read) {
                    val value = buffer[index].toInt()
                    byteBuffer.write(value and 0xFF)
                    byteBuffer.write((value shr 8) and 0xFF)
                }
                if (!isSessionActive(session)) break
                val capturedPcm = byteBuffer.toByteArray()
                val isolated = echoSuppressor.processCaptured(capturedPcm)
                if (isolated.echoDetected) {
                    val count = echoSuppressedChunks.incrementAndGet()
                    if (count == 1L || count % 50L == 0L) {
                        Log.i(
                            TAG,
                            "Removed telephony injection from downlink capture " +
                                "(chunks=$count correlation=${"%.3f".format(isolated.correlation)})"
                        )
                    }
                }
                val audioBase64 = Base64.encodeToString(isolated.pcm, Base64.NO_WRAP)
                webSocketClient.sendAudio(audioBase64, "downlink", session)
            }
        } catch (_: CancellationException) {
            // Normal call-end path.
        } catch (e: Exception) {
            if (isSessionActive(session)) {
                failSession(session, "Capture stream failed: ${e.message ?: e.javaClass.simpleName}", e)
            }
        } finally {
            if (activeRecord.compareAndSet(record, null)) releaseRecord(record)
        }
    }

    @Synchronized
    fun stopCapture() {
        captureJob?.cancel()
        captureJob = null
        releaseRecord(activeRecord.getAndSet(null))
    }

    /** Queue one bounded PCM chunk for telephony uplink injection without blocking WebSocket I/O. */
    @Synchronized
    fun playAudio(pcmAudio: ByteArray, expectedSession: Long, expectedGeneration: Long) {
        val reason = PlaybackChunkPolicy.rejectionReason(
            callActive.get(),
            expectedSession,
            sessionCounter.get(),
            pcmAudio
        )
        if (reason != null) {
            reportError("Telephony playback rejected: $reason")
            return
        }
        when (val admission = outputState.admit(expectedGeneration, pcmAudio)) {
            is PlaybackOutputState.Admission.Dropped -> {
                if (expectedGeneration <= 0) {
                    reportError("Telephony playback rejected: ${admission.reason}")
                } else {
                    // Superseded output generation: drop quietly without failing the call.
                    Log.w(TAG, "Dropped stale play_audio chunk (${admission.reason} generation=$expectedGeneration)")
                }
            }
            is PlaybackOutputState.Admission.Overflow ->
                reportError("Telephony playback queue is unavailable or full")
            is PlaybackOutputState.Admission.Queued ->
                admission.freshQueue?.let { startPlaybackWriter(sessionCounter.get(), it) }
        }
    }

    @Synchronized
    fun markPlaybackComplete(expectedSession: Long, expectedGeneration: Long): Boolean {
        if (!callActive.get() || expectedSession <= 0 || expectedSession != sessionCounter.get()) {
            return false
        }
        if (expectedGeneration <= 0) return false
        return outputState.markPlaybackComplete(expectedGeneration)
    }

    /**
     * Generation-bound playback stop, phase 1: the non-suspending decision.
     *
     * Runs in backend message order on the WebSocket reader thread, serialized
     * with [playAudio] admission, so a stop ordered before a later chunk can
     * never be lost to that chunk's generation bump. The accepted decision
     * supersedes the output generation, closes the queue, and captures the
     * exact writer/track identities cleanup must target. Stale session/
     * generation requests are rejected without acknowledgement.
     */
    @Synchronized
    fun decideStop(expectedSession: Long, expectedGeneration: Long): PlaybackStopPlan {
        val decision = outputState.decideStop(
            activeCall = callActive.get(),
            expectedSession = expectedSession,
            currentSession = sessionCounter.get(),
            expectedGeneration = expectedGeneration,
        )
        if (decision is PlaybackOutputState.StopDecision.Rejected) {
            Log.w(
                TAG,
                "Rejected stop_audio: ${decision.reason} " +
                    "(session=$expectedSession generation=$expectedGeneration)"
            )
            return PlaybackStopPlan.Rejected(expectedSession, expectedGeneration, decision.reason)
        }
        return PlaybackStopPlan.Accepted(
            callSession = expectedSession,
            outputGeneration = expectedGeneration,
            writer = writerGate.currentWriter(),
            track = activeTrack.get(),
        )
    }

    /**
     * Generation-bound playback stop, phase 2: bounded structured cleanup.
     *
     * Bound to the identities captured at decision time: cancels and joins only
     * the captured writer (never a replacement), and releases only the captured
     * track (the writer's own cleanup tail already records its release failure
     * as [playbackCleanupError]). Returns success only after the old writer is
     * quiescent; any cleanup failure is explicit failure evidence. WebSocket
     * I/O stays responsive and caller capture/STT is untouched.
     */
    suspend fun completeStop(plan: PlaybackStopPlan.Accepted): PlaybackStopOutcome {
        playbackCleanupError = null
        val joinError = plan.writer?.let { writerGate.cancelAndJoin(it) }
        val releaseError = if (activeTrack.compareAndSet(plan.track, null)) {
            releaseTrack(plan.track)
        } else {
            // A different track owns the slot now (or the writer's cleanup tail
            // already released this one): never release a replacement track.
            null
        }
        val cleanupError = joinError ?: playbackCleanupError ?: releaseError
        if (cleanupError != null) {
            Log.e(
                TAG,
                "Telephony playback cleanup failed (session=${plan.callSession} " +
                    "generation=${plan.outputGeneration}): $cleanupError"
            )
            return PlaybackStopOutcome.CleanupFailed(plan.callSession, plan.outputGeneration, cleanupError)
        }

        Log.i(
            TAG,
            "Telephony playback interrupted (session=${plan.callSession} " +
                "generation=${plan.outputGeneration})"
        )
        return PlaybackStopOutcome.Stopped(plan.callSession, plan.outputGeneration)
    }

    private fun startPlaybackWriter(session: Long, queue: Channel<PlaybackQueueItem>) {
        writerGate.start(
            scope = scope,
            onBlocked = { reason ->
                if (isSessionActive(session)) {
                    failSession(session, "Telephony playback replacement blocked: $reason")
                }
            },
            block = { playbackLoop(session, queue) },
        )
    }

    private suspend fun playbackLoop(session: Long, queue: Channel<PlaybackQueueItem>) {
        var track: PlaybackSink? = null
        var writtenFrames = 0L
        var framesAtLastReceipt = 0L
        var lastReceiptGeneration = 0L
        try {
            for (item in queue) {
                if (item is PlaybackQueueItem.Drain) {
                    val generation = item.outputGeneration
                    val active = track
                    val newlyWritten = writtenFrames - framesAtLastReceipt
                    // Empty (nothing newly written) and duplicate generations are
                    // not a successful drain. A matching sentinel still waits
                    // until the sink head has caught every written frame.
                    if (
                        generation <= 0L ||
                        generation == lastReceiptGeneration ||
                        active == null ||
                        newlyWritten <= 0L
                    ) {
                        continue
                    }
                    try {
                        withTimeout(drainTimeoutMs) {
                            while (currentCoroutineContext().isActive &&
                                isSessionActive(session) &&
                                !PlaybackDrainPolicy.isDrained(
                                    active.playbackHeadPosition, writtenFrames
                                )
                            ) {
                                delay(5)
                            }
                        }
                    } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                        if (isSessionActive(session)) {
                            failSession(session, "Telephony playback drain timed out")
                        }
                        break
                    }
                    if (currentCoroutineContext().isActive && isSessionActive(session)) {
                        // A rejected or thrown send is not a successful drain.
                        // Receipt cursors stay put so a later sentinel for this
                        // generation can retry. Cancellation still propagates
                        // so stop/cleanup releases the sink without a receipt.
                        // The call is not failed: a missing socket accept is
                        // not playback-loop failure.
                        var sendError: String? = null
                        val accepted = try {
                            webSocketClient.sendPlaybackComplete(session, generation)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            sendError = e.message ?: e.javaClass.simpleName
                            false
                        }
                        if (accepted) {
                            lastReceiptGeneration = generation
                            framesAtLastReceipt = writtenFrames
                        } else if (currentCoroutineContext().isActive) {
                            val detail = sendError?.let { " error=$it" } ?: ""
                            Log.w(
                                TAG,
                                "playback_finished not delivered (session=$session " +
                                    "generation=$generation$detail); receipt state unchanged"
                            )
                        }
                    }
                    continue
                }
                val pcmAudio = (item as PlaybackQueueItem.Audio).pcm
                if (!currentCoroutineContext().isActive || !isSessionActive(session)) break
                if (track == null) {
                    track = createSink()
                    val installed = synchronized(this@AudioBridge) {
                        isSessionActive(session) && activeTrack.compareAndSet(null, track)
                    }
                    if (!installed) {
                        releaseTrack(track)
                        track = null
                        break
                    }
                    track.play()
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        throw IllegalStateException("Telephony AudioTrack did not start")
                    }
                }

                var offset = 0
                while (
                    offset < pcmAudio.size &&
                    currentCoroutineContext().isActive &&
                    isSessionActive(session)
                ) {
                    val written = track.write(
                        pcmAudio,
                        offset,
                        pcmAudio.size - offset,
                        AudioTrack.WRITE_NON_BLOCKING
                    )
                    if (written < 0) throw IllegalStateException("Telephony AudioTrack write failed: $written")
                    if (written == 0) {
                        delay(5)
                    } else {
                        echoSuppressor.noteInjected(pcmAudio.copyOfRange(offset, offset + written))
                        writtenFrames += written / 2L
                        offset += written
                    }
                }
            }
        } catch (_: CancellationException) {
            // Normal call-end path.
        } catch (e: Exception) {
            if (isSessionActive(session)) {
                failSession(session, "Telephony injection failed: ${e.message ?: e.javaClass.simpleName}", e)
            }
        } finally {
            track?.let {
                if (activeTrack.compareAndSet(it, null)) {
                    releaseTrack(it)?.let { error -> playbackCleanupError = error }
                }
            }
        }
    }

    private fun createSink(): PlaybackSink {
        sinkFactory?.let { return it() }
        return AudioTrackPlaybackSink(createTelephonyTrack())
    }

    private fun createTelephonyTrack(): AudioTrack {
        val telephonyOutput = requireAudioManager()
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .find { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            ?: throw IllegalStateException("Telephony output route unavailable")
        val channelConfig = AudioFormat.CHANNEL_OUT_MONO
        val bufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, channelConfig, AUDIO_FORMAT)
        if (bufferSize <= 0) throw IllegalStateException("Invalid playback buffer size: $bufferSize")

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(channelConfig)
            .setEncoding(AUDIO_FORMAT)
            .build()
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            throw IllegalStateException("Telephony AudioTrack did not initialize")
        }
        if (!track.setPreferredDevice(telephonyOutput)) {
            track.release()
            throw IllegalStateException("Failed to select telephony output route")
        }
        return track
    }

    @Synchronized
    fun stopPlayback() {
        outputState.close()
        writerGate.cancel()
        releaseTrack(activeTrack.getAndSet(null))
    }

    @Synchronized
    fun release() {
        closeSessionLocked()
        scope.cancel()
    }

    @Synchronized
    private fun failSession(session: Long, message: String, cause: Throwable? = null) {
        if (!isSessionActive(session)) return
        reportError(message, cause, session)
        closeSessionLocked()
    }

    private fun releaseRecord(record: AudioRecord?) {
        if (record == null) return
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "AudioRecord was already stopped", e)
        } finally {
            record.release()
        }
    }

    /** Flush, stop, and release a sink. Returns failure evidence instead of swallowing errors. */
    private fun releaseTrack(track: PlaybackSink?): String? {
        if (track == null) return null
        var failure: String? = null
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                track.flush()
                track.stop()
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "AudioTrack was already stopped", e)
            failure = "AudioTrack flush/stop failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            try {
                track.release()
            } catch (e: Exception) {
                if (failure == null) {
                    failure = "AudioTrack release failed: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
        return failure
    }

    private fun reportError(message: String, cause: Throwable? = null, failedSession: Long = 0L) {
        if (cause == null) Log.e(TAG, message) else Log.e(TAG, message, cause)
        listener?.onAudioError(message, failedSession)
    }
}
