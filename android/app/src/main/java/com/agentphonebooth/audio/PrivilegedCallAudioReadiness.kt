/*
 * SPDX-FileCopyrightText: 2026 PIR8 Software
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.agentphonebooth.audio

data class CallAudioReadiness(
    val blockers: List<String>
) {
    val ready: Boolean
        get() = blockers.isEmpty()
}

object PrivilegedCallAudioReadiness {
    fun evaluate(
        recordAudioGranted: Boolean,
        captureAudioOutputGranted: Boolean,
        modifyPhoneStateGranted: Boolean,
        telephonyOutputPresent: Boolean
    ): CallAudioReadiness {
        val blockers = buildList {
            if (!recordAudioGranted) add("RECORD_AUDIO not granted")
            if (!captureAudioOutputGranted) add("CAPTURE_AUDIO_OUTPUT not granted")
            if (!modifyPhoneStateGranted) add("MODIFY_PHONE_STATE not granted")
            if (!telephonyOutputPresent) add("Telephony output route unavailable")
        }
        return CallAudioReadiness(blockers)
    }
}

object PlaybackChunkPolicy {
    const val MAX_PCM_BYTES = 3200

    fun rejectionReason(
        activeCall: Boolean,
        expectedSession: Long,
        currentSession: Long,
        pcmAudio: ByteArray
    ): String? {
        if (!activeCall) return "No active physical call"
        if (expectedSession <= 0 || expectedSession != currentSession) {
            return "Call-audio session mismatch"
        }
        if (pcmAudio.size > MAX_PCM_BYTES) return "PCM chunk exceeds $MAX_PCM_BYTES bytes"
        if (pcmAudio.size % 2 != 0) return "PCM chunk is not 16-bit aligned"
        return null
    }
}

object PlaybackDrainPolicy {
    fun isDrained(playbackHeadFrames: Long, writtenFrames: Long): Boolean =
        writtenFrames <= 0L || playbackHeadFrames >= writtenFrames
}
