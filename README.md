# Agent Phonebooth

`agent-phonebooth` is the repository name. Its reusable Python package is `phonebooth-core` (import `phonebooth_core`).

Build a local voice agent on Pipecat without adopting a particular phone, backend, or agent policy. This package provides two adapters: `LocalGGUFLLMService` streams a local chat model's reply as Pipecat frames; `PauseMergingWhisperSTTService` buffers speech across short pauses before sending it to Whisper.

## Try a streaming turn

From the root of this checkout, on Linux with Python 3.12 and `venv` installed:

```sh
python3.12 -m venv .venv
. .venv/bin/activate
python -m pip install .
python examples/quickstart.py
python -m unittest discover -s tests -p test_quickstart.py
```

The first install downloads Python dependencies. Running the example needs no API keys, model files, microphone, GPU, phone, or server. The reply on stdout is `Hello from a synthetic stream.` Pipecat also writes diagnostics to stderr. The example sends a message through a real pipeline, observes two text frames inside one response, and checks the completed receipt. Only the token generator is synthetic. This exercises integration, not model quality or telephone audio.

## Use the adapters in your own pipeline

- For **real local generation**, install `python -m pip install '.[gguf]'` and construct `LocalGGUFLLMService(model_path=...)` with your own compatible GGUF model. Its native dependency may require a compiler. Do not set `_llm` as the synthetic example does; the service loads the real model at startup. A missing model is an error.
- For **speech recognition**, install `python -m pip install '.[whisper]'` and import `PauseMergingWhisperSTTService` from `phonebooth_core.pause_merging_stt`. `merge_grace_secs` controls how long it waits for speech to resume before transcribing a group. Pipecat still owns turn detection. Supply your own model settings and audio input.

This is a **source preview** of the reusable toolkit, not the deployed PhoneBooth app or an installation from PyPI. It starts from the reviewed 0.2.1 adapters, with standalone packaging and explicit settings defaults for Pipecat 1.16.0. The Android transport, caller policies, recordings, and credentials are intentionally absent. 

## License

Copyright © 2026 PIR8 Software. The original code and documentation are licensed under [AGPL-3.0-only](LICENSE). Commercial use is allowed under the AGPL. For different terms, see [commercial licensing](COMMERCIAL-LICENSE.md). [Branding](TRADEMARKS.md) and [third-party dependencies](THIRD-PARTY-NOTICES.md) are covered separately.
