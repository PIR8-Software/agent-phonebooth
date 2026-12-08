/*
 * SPDX-FileCopyrightText: 2026 PIR8 Software
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.agentphonebooth.service

import android.util.Base64
import com.agentphonebooth.audio.AudioBridge
import com.agentphonebooth.audio.PhoneCallSession
import com.agentphonebooth.audio.PlaybackChunkPolicy
import com.agentphonebooth.audio.PlaybackStopPlan
import com.agentphonebooth.models.CallState
import com.agentphonebooth.models.WsMessage
import com.agentphonebooth.util.Log

/**
 * Playback commands from the backend, in WebSocket message order.
 *
 * Moved out of [BridgeService.onMessage] so tests can execute this control
 * path without starting the foreground service. [BridgeService] calls these
 * functions and does not keep a second copy. Log tag stays `BridgeService`.
 */
internal object BridgePlaybackControl {
    private const val TAG = "BridgeService"

    fun playAudio(
        message: WsMessage,
        callState: CallState,
        currentAudioSession: Long,
        audioBridge: AudioBridge,
        onError: (String) -> Unit,
    ) {
        if (callState != CallState.ACTIVE) {
            Log.w(TAG, "Rejected play_audio without an active physical call")
            return
        }
        val audioB64 = message.data["audio"] as? String ?: return
        val expectedSession = PhoneCallSession.parse(message.data["call_session"])
        val expectedGeneration = PhoneCallSession.parse(message.data["output_generation"])
        if (audioB64.length > 4300) {
            onError("Rejected oversized call-audio payload")
            return
        }
        val audioBytes = try {
            Base64.decode(audioB64, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            onError("Rejected malformed call-audio payload")
            return
        }
        PlaybackChunkPolicy.rejectionReason(
            true,
            expectedSession,
            currentAudioSession,
            audioBytes,
        )?.let {
            onError("Rejected call-audio payload: $it")
            return
        }
        audioBridge.playAudio(audioBytes, expectedSession, expectedGeneration)
    }

    fun playbackComplete(
        message: WsMessage,
        callState: CallState,
        currentAudioSession: Long,
        audioBridge: AudioBridge,
    ) {
        val expectedSession = PhoneCallSession.parse(message.data["call_session"])
        val expectedGeneration = PhoneCallSession.parse(message.data["output_generation"])
        if (
            expectedGeneration <= 0 ||
            callState != CallState.ACTIVE ||
            expectedSession != currentAudioSession
        ) {
            Log.w(TAG, "Rejected playback_complete for stale/non-active call session or missing output generation")
            return
        }
        audioBridge.markPlaybackComplete(expectedSession, expectedGeneration)
    }

    /**
     * Returns the stop plan when the message was admitted to [AudioBridge.decideStop].
     * A null return is the same early reject [BridgeService] used to return on.
     * The service still owns launching [AudioBridge.completeStop].
     */
    fun stopPlan(
        message: WsMessage,
        callState: CallState,
        currentAudioSession: Long,
        audioBridge: AudioBridge,
    ): PlaybackStopPlan? {
        val expectedSession = PhoneCallSession.parse(message.data["call_session"])
        val expectedGeneration = PhoneCallSession.parse(message.data["output_generation"])
        if (
            expectedGeneration <= 0 ||
            callState != CallState.ACTIVE ||
            expectedSession != currentAudioSession
        ) {
            Log.w(TAG, "Rejected stop_audio for stale/non-active call session or missing output generation")
            return null
        }
        return when (val plan = audioBridge.decideStop(expectedSession, expectedGeneration)) {
            is PlaybackStopPlan.Rejected -> {
                Log.w(TAG, "Rejected stop_audio: ${plan.error}")
                plan
            }
            is PlaybackStopPlan.Accepted -> plan
        }
    }
}
