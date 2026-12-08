/*
 * SPDX-FileCopyrightText: 2026 PIR8 Software
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.agentphonebooth.audio

import android.media.AudioTrack

/**
 * The playback-loop's device sink. Production wraps a telephony [AudioTrack].
 * Tests inject a sink so the real queue loop can run without a telephony HAL.
 * This is not a second playback implementation.
 */
interface PlaybackSink {
    val playbackHeadPosition: Long
    val playState: Int
    fun play()
    fun write(pcm: ByteArray, offset: Int, size: Int, writeMode: Int): Int
    fun pause()
    fun flush()
    fun stop()
    fun release()
}

/** Production adapter. Every call is the matching [AudioTrack] call. */
internal class AudioTrackPlaybackSink(
    private val track: AudioTrack,
) : PlaybackSink {
    override val playbackHeadPosition: Long
        get() = track.playbackHeadPosition.toLong()
    override val playState: Int
        get() = track.playState

    override fun play() {
        track.play()
    }

    override fun write(pcm: ByteArray, offset: Int, size: Int, writeMode: Int): Int =
        track.write(pcm, offset, size, writeMode)

    override fun pause() {
        track.pause()
    }

    override fun flush() {
        track.flush()
    }

    override fun stop() {
        track.stop()
    }

    override fun release() {
        track.release()
    }
}
