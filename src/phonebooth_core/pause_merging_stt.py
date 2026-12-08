"""Pause-merging Whisper STT adapter for the Phonebooth core.

pipecat's SegmentedSTTService transcribes each VAD speech segment in isolation.
On one utterance broken by short pauses, those impoverished per-pause clips
mishear content the exact same recognizer transcribes correctly when the pauses
stay in the audio. For example, a correction after a short pause can belong
to the same utterance as the phrase it corrects.

This adapter keeps pipecat's VAD, turn and interruption machinery as the sole
turn owner and changes only the RECOGNIZER segmentation: VAD segments separated
by pauses shorter than ``merge_grace_secs`` are buffered as one continuous
stretch (pause audio included) and transcribed once, when the pause cluster
ends. The finalized-transcript protocol the turn-stop strategy waits on is
preserved: exactly one TranscriptionFrame per cluster, finalized when its
segment is the latest (same numbering semantics as the base class).

Core/reusable: no deployment or model configuration lives here; the caller
supplies model and timing settings. FAIL-LOUD contract inherited from
WhisperSTTService: a missing/unloadable model raises at construction and there
is no scripted or silent fallback.
"""

import asyncio

from pipecat.frames.frames import (
    CancelFrame,
    EndFrame,
    VADUserStartedSpeakingFrame,
    VADUserStoppedSpeakingFrame,
)
from pipecat.services.whisper.stt import WhisperSTTService


class PauseMergingWhisperSTTService(WhisperSTTService):
    """WhisperSTTService that transcribes a pause-separated stretch as one segment.

    Args:
        merge_grace_secs: How long after a VAD speech stop to wait for the user
            to resume before cutting and transcribing. A resume within the
            window keeps accumulating (the pause audio stays in the buffer);
            a quiet window ends the recognizer segment. Must exceed the
            intra-utterance VAD stop->start gaps it should bridge.
    """

    def __init__(self, *, merge_grace_secs: float = 0.5, **kwargs):
        super().__init__(**kwargs)
        self._merge_grace_secs = merge_grace_secs
        self._collecting = False
        self._merge_task: asyncio.Task | None = None
        self._last_vad_frame: VADUserStoppedSpeakingFrame | VADUserStartedSpeakingFrame | None = None

    async def _handle_user_started_speaking(self, frame: VADUserStartedSpeakingFrame):
        # A resume inside the grace window means the pause was intra-utterance:
        # cancel the pending cut and keep accumulating.
        if self._merge_task is not None:
            await self.cancel_task(self._merge_task)
            self._merge_task = None
        self._last_vad_frame = frame
        await super()._handle_user_started_speaking(frame)  # buffer.start() + segment count
        self._collecting = True

    async def _handle_user_stopped_speaking(self, frame: VADUserStoppedSpeakingFrame):
        # Hold the cut: schedule the flush after the merge grace window instead
        # of cutting the segment here.
        self._last_vad_frame = frame
        if self._collecting and self._merge_task is None:
            self._merge_task = self.create_task(self._merge_flush_handler())

    async def _merge_flush_handler(self):
        try:
            await asyncio.sleep(self._merge_grace_secs)
        except asyncio.CancelledError:
            return
        finally:
            self._merge_task = None
        await self._flush_segment()

    async def _flush_segment(self):
        if self._collecting and self._last_vad_frame is not None:
            self._collecting = False
            # Base semantics: cut the buffer, pad, and enqueue for transcription.
            await super()._handle_user_stopped_speaking(self._last_vad_frame)

    async def stop(self, frame: EndFrame):
        # Graceful end: transcribe what is buffered instead of dropping it.
        await self._flush_segment()
        await super().stop(frame)

    async def cancel(self, frame: CancelFrame):
        if self._merge_task is not None:
            await self.cancel_task(self._merge_task)
            self._merge_task = None
        self._collecting = False
        await super().cancel(frame)

    async def cleanup(self):
        if self._merge_task is not None:
            await self.cancel_task(self._merge_task)
            self._merge_task = None
        # Also drop collection state: a VAD event arriving after cleanup must
        # never schedule a stale flush (race regression R4 in
        # test_pause_merging_stt_races.py).
        self._collecting = False
        await super().cleanup()
