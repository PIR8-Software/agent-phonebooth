"""LocalGGUFLLMService — Pipecat LLMService backed by llama-cpp-python (in-process).

Runs a released GGUF chat model locally on CPU. No daemon, no network, no API
credentials. Streaming token generation is cancellable at token granularity so
Pipecat's native interruption path (InterruptionFrame -> frame-processor task
cancel) truncates generation mid-stream exactly as it does for hosted services.

FAIL-LOUD CONTRACT: missing model file raises at construction; an unloadable
model raises at start. A cancelled generation is recorded as `interrupted` in
the inference receipt — never replaced by a scripted reply.
"""

import asyncio
import time
from pathlib import Path

from loguru import logger

from pipecat.frames.frames import (
    Frame,
    LLMContextFrame,
    LLMFullResponseEndFrame,
    LLMFullResponseStartFrame,
)
from pipecat.processors.aggregators.llm_context import LLMContext, standard_message_text
from pipecat.processors.frame_processor import FrameDirection
from pipecat.services.llm_service import LLMService
from pipecat.services.settings import LLMSettings


class LocalGGUFLLMService(LLMService):
    """Pipecat LLMService over an in-process llama.cpp GGUF model."""

    def __init__(
        self,
        *,
        model_path: str | Path,
        n_ctx: int = 2048,
        n_threads: int = 4,
        n_batch: int = 256,
        max_tokens: int = 160,
        temperature: float = 0.2,
        system_instruction: str | None = None,
        on_inference=None,
        **kwargs,
    ):
        self._model_path = Path(model_path)
        if not self._model_path.exists():
            raise FileNotFoundError(
                f"FAIL-LOUD: local GGUF model file missing: {self._model_path}"
            )
        settings = LLMSettings(
            model=self._model_path.name,
            system_instruction=system_instruction,
            temperature=temperature,
            max_tokens=max_tokens,
            # Explicitly mark settings this adapter does not implement.
            top_p=None,
            top_k=None,
            frequency_penalty=None,
            presence_penalty=None,
            seed=None,
            filter_incomplete_user_turns=False,
            user_turn_completion_config=None,
        )
        super().__init__(settings=settings, **kwargs)
        self._n_ctx = n_ctx
        self._n_threads = n_threads
        self._n_batch = n_batch
        self._llm = None
        self._load_ms: float | None = None
        self._on_inference = on_inference
        self._inference_count = 0

    @property
    def load_ms(self) -> float | None:
        return self._load_ms

    async def start(self, frame):
        await super().start(frame)
        if self._llm is None:
            from llama_cpp import Llama

            t0 = time.perf_counter()
            self._llm = Llama(
                model_path=str(self._model_path),
                n_ctx=self._n_ctx,
                n_threads=self._n_threads,
                n_batch=self._n_batch,
                verbose=False,
            )
            self._load_ms = (time.perf_counter() - t0) * 1000
            logger.info(
                f"{self}: loaded {self._model_path.name} in {self._load_ms:.0f}ms (CPU, in-process)"
            )

    async def cleanup(self):
        self._llm = None
        await super().cleanup()

    async def process_frame(self, frame: Frame, direction: FrameDirection):
        await super().process_frame(frame, direction)
        if isinstance(frame, LLMContextFrame):
            await self._process_context(frame.context)
        else:
            await self.push_frame(frame, direction)

    def _chat_messages(self, context: LLMContext) -> list[dict]:
        messages = []
        for msg in context.get_messages():
            role = msg.get("role", "user") if isinstance(msg, dict) else "user"
            text = standard_message_text(msg)
            if text:
                messages.append({"role": role, "content": text})
        return messages

    async def _process_context(self, context: LLMContext):
        if self._llm is None:
            raise RuntimeError("FAIL-LOUD: local GGUF model not loaded")

        messages = self._chat_messages(context)
        self._inference_count += 1
        inference_no = self._inference_count

        t0 = time.perf_counter()
        first_token_ms: float | None = None
        reply_parts: list[str] = []
        interrupted = False

        try:
            await self.push_frame(LLMFullResponseStartFrame())
            await self.start_ttfb_metrics()
            await self.start_processing_metrics()

            def _make_generator():
                return self._llm.create_chat_completion(
                    messages=messages,
                    max_tokens=self._settings.max_tokens,
                    temperature=self._settings.temperature,
                    stream=True,
                )

            generator = await asyncio.to_thread(_make_generator)
            while True:
                chunk = await asyncio.to_thread(next, generator, None)
                if chunk is None:
                    break
                delta = chunk.get("choices", [{}])[0].get("delta", {})
                text = delta.get("content")
                if text:
                    if first_token_ms is None:
                        first_token_ms = (time.perf_counter() - t0) * 1000
                        await self.stop_ttfb_metrics()
                    reply_parts.append(text)
                    await self._push_llm_text(text)
        except asyncio.CancelledError:
            # Native interruption path cancelled this generation mid-stream.
            interrupted = True
            raise
        except Exception as e:
            # Fail loud: surface the error; never substitute a scripted reply.
            await self.push_error(error_msg=f"local GGUF inference failed: {e}", exception=e)
            raise
        finally:
            total_ms = (time.perf_counter() - t0) * 1000
            await self.stop_processing_metrics()
            await self.push_frame(LLMFullResponseEndFrame())
            if self._on_inference:
                receipt = {
                    "inference_no": inference_no,
                    "model": self._model_path.name,
                    "messages": [dict(m) for m in messages],
                    "reply": "".join(reply_parts),
                    "first_token_ms": None if first_token_ms is None else round(first_token_ms, 1),
                    "total_ms": round(total_ms, 1),
                    "interrupted": interrupted,
                }
                try:
                    self._on_inference(receipt)
                except Exception:  # receipt hook must never break the pipeline
                    logger.exception("on_inference receipt hook failed")
