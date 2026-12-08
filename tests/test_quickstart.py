import asyncio
import unittest

from pipecat.frames.frames import (
    LLMFullResponseEndFrame,
    LLMFullResponseStartFrame,
    LLMTextFrame,
)

from examples.quickstart import run_quickstart


class QuickstartTest(unittest.IsolatedAsyncioTestCase):
    async def test_synthetic_model_streams_one_complete_response(self):
        frames = []
        receipts = []
        await asyncio.wait_for(run_quickstart(frames.append, receipts.append), timeout=10)

        self.assertEqual(
            [type(frame) for frame in frames],
            [
                LLMFullResponseStartFrame,
                LLMTextFrame,
                LLMTextFrame,
                LLMFullResponseEndFrame,
            ],
        )
        self.assertEqual(
            [frame.text for frame in frames[1:3]],
            ["Hello", " from a synthetic stream."],
        )
        self.assertEqual(len(receipts), 1)
        self.assertEqual(receipts[0]["inference_no"], 1)
        self.assertEqual(
            receipts[0]["messages"], [{"role": "user", "content": "Say hello."}]
        )
        self.assertEqual(receipts[0]["reply"], "Hello from a synthetic stream.")
        self.assertFalse(receipts[0]["interrupted"])


if __name__ == "__main__":
    unittest.main()
