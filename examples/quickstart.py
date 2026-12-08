"""Stream a synthetic reply through the installed PhoneBooth GGUF adapter."""

import asyncio
from pathlib import Path
from tempfile import TemporaryDirectory

from phonebooth_core.local_llm import LocalGGUFLLMService
from pipecat.frames.frames import (
    EndFrame,
    LLMContextFrame,
    LLMFullResponseEndFrame,
    LLMFullResponseStartFrame,
    LLMTextFrame,
)
from pipecat.pipeline.pipeline import Pipeline
from pipecat.pipeline.runner import PipelineRunner
from pipecat.pipeline.task import PipelineTask
from pipecat.processors.aggregators.llm_context import LLMContext
from pipecat.processors.frame_processor import FrameProcessor


class SyntheticModel:
    """Implement the chat-completion stream used by the adapter."""

    def create_chat_completion(self, *, messages, max_tokens, temperature, stream):
        if not stream:
            raise ValueError("This delegate only supports streaming")
        for fragment in ("Hello", " from a synthetic stream."):
            yield {"choices": [{"delta": {"content": fragment}}]}


class ReplyObserver(FrameProcessor):
    def __init__(self, on_frame):
        super().__init__()
        self._on_frame = on_frame

    async def process_frame(self, frame, direction):
        await super().process_frame(frame, direction)
        if isinstance(
            frame, (LLMFullResponseStartFrame, LLMTextFrame, LLMFullResponseEndFrame)
        ):
            self._on_frame(frame)
        await self.push_frame(frame, direction)


async def run_quickstart(on_frame, on_inference=None):
    # The adapter checks that the configured path exists. The empty marker is
    # created for this run and is never opened as model weights.
    with TemporaryDirectory() as directory:
        marker = Path(directory) / "synthetic-model"
        marker.touch()
        service = LocalGGUFLLMService(model_path=marker, on_inference=on_inference)
        # Preload the model delegate so start() skips the native GGUF loader.
        service._llm = SyntheticModel()
        task = PipelineTask(Pipeline([service, ReplyObserver(on_frame)]))
        context = LLMContext([{"role": "user", "content": "Say hello."}])
        await task.queue_frames([LLMContextFrame(context), EndFrame()])
        await PipelineRunner(handle_sigint=False).run(task)


def print_reply(frame):
    if isinstance(frame, LLMTextFrame):
        print(frame.text, end="", flush=True)
    elif isinstance(frame, LLMFullResponseEndFrame):
        print()


if __name__ == "__main__":
    asyncio.run(run_quickstart(print_reply))
