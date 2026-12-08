# GGUF adapter quickstart

After installing the package and its Pipecat dependencies, run these commands
from the project root.

```sh
python examples/quickstart.py
python -m unittest discover -s tests -p test_quickstart.py
```

The example prints `Hello from a synthetic stream.` as two text fragments
arrive. It sends a user message through a Pipecat pipeline and uses the
installed GGUF adapter to turn streamed chat-completion deltas into text frames
within a single response. The regression checks the response boundaries,
fragment order, and inference receipt.

The delegate always returns the same two fragments. The example sets the
adapter's internal model field to exercise streaming without starting the
native model loader. The only model path points to an empty temporary marker
created for the run. This demonstrates frame and receipt handling under normal
completion. Real GGUF loading and inference, interruption, and speech
processing are outside the example.
