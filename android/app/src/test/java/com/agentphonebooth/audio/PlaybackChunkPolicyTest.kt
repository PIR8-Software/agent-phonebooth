package com.agentphonebooth.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackChunkPolicyTest {
    @Test
    fun activeCallAcceptsOneAlignedHundredMillisecondChunk() {
        assertNull(PlaybackChunkPolicy.rejectionReason(true, 7, 7, ByteArray(3200)))
    }

    @Test
    fun idleCallRejectsPlayback() {
        assertEquals(
            "No active physical call",
            PlaybackChunkPolicy.rejectionReason(false, 7, 7, ByteArray(3200))
        )
    }

    @Test
    fun oversizedChunkIsRejected() {
        assertEquals(
            "PCM chunk exceeds 3200 bytes",
            PlaybackChunkPolicy.rejectionReason(true, 7, 7, ByteArray(3202))
        )
    }

    @Test
    fun oddLengthPcmIsRejected() {
        assertEquals(
            "PCM chunk is not 16-bit aligned",
            PlaybackChunkPolicy.rejectionReason(true, 7, 7, ByteArray(3199))
        )
    }

    @Test
    fun staleCallSessionCannotCrossIntoTheNextCall() {
        assertEquals(
            "Call-audio session mismatch",
            PlaybackChunkPolicy.rejectionReason(true, 7, 8, ByteArray(3200))
        )
    }

    @Test
    fun playbackCompletionWaitsForAudioTrackDrain() {
        assertEquals(false, PlaybackDrainPolicy.isDrained(999, 1000))
        assertEquals(true, PlaybackDrainPolicy.isDrained(1000, 1000))
        assertEquals(true, PlaybackDrainPolicy.isDrained(1200, 1000))
    }
}