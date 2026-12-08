# Agent Phonebooth

Agent Phonebooth started as a way to give a voice agent its own Android phone: a caller speaks, the agent listens and replies, and the caller can interrupt it mid-sentence. **This repository is the reusable Python voice toolkit from that project, not a phone app.** Use it if you want to connect local speech recognition or a local chat model to your own voice application without adopting a particular phone, backend, or call policy.

## How it works

Imagine a caller says “Send it on Thursday … actually, Friday.” Cutting the audio at the first pause can leave the recognizer with two fragments. The [Whisper adapter](src/phonebooth_core/pause_merging_stt.py) waits briefly after speech stops (0.5 seconds by default). If speech resumes in that window, it keeps the audio together and sends it to Whisper as one segment. Pipecat, the Python framework that moves audio and messages between components, still decides when the conversational turn ends.

The [GGUF adapter](src/phonebooth_core/local_llm.py) handles the other side of the exchange: it takes conversation messages, runs a local chat model through llama.cpp, and emits reply text in pieces as it is generated. Your application can pass those pieces to a text-to-speech engine instead of waiting for the entire reply.

| Part of a voice application | Who supplies it? |
|---|---|
| Audio input, speech detection, and conversation context | Your application and Pipecat |
| Grouping short pauses for Whisper; streaming replies from a local GGUF model | **This package**, `phonebooth-core` |
| Voice synthesis, audio playback, and any telephone connection | Your application |

There is no dialer, SMS service, APK, Android bridge, or model download bundled here. Cloning this repo will not make a call. You can start on a computer without owning a phone.

## What you need

| Goal | Requirements |
|---|---|
| Run the example below | Git, Python with `venv` and pip, and internet for the first dependency install. Linux with Python 3.12 is the verified setup. No model, GPU, API key, microphone, or phone is needed. |
| Transcribe real audio | Install `python -m pip install '.[whisper]'`. Supply a compatible Whisper model and a stream of audio and speech-start/stop events from your application. |
| Generate real replies locally | Install `python -m pip install '.[gguf]'`. Supply a compatible GGUF model file and pass its path to `LocalGGUFLLMService(model_path=...)`. The native llama.cpp dependency may need a compiler. Memory requirements depend on the model. |

## Try one streaming reply

```sh
git clone https://github.com/PIR8-Software/agent-phonebooth.git
cd agent-phonebooth
python3.12 -m venv .venv
. .venv/bin/activate
python -m pip install .
python examples/quickstart.py
python -m unittest discover -s tests -p test_quickstart.py
```

Expected stdout: `Hello from a synthetic stream.` Pipecat writes diagnostics to stderr. The [example](examples/quickstart.py) uses a real Pipecat pipeline and the installed GGUF adapter. Only the model is a stand-in: it returns two known fragments so you can see how streaming works without downloading weights. You won't hear audio. The regression checks the order of the fragments, the start and end of the reply, and the final response record.

## What has actually been verified?

| Environment | Result | What that establishes |
|---|---|---|
| **Public toolkit:** clean Linux checkout, CPython 3.12.3, Pipecat 1.16.0 | Installed from source into a fresh virtual environment. The streaming example ran and its regression passed. With the Whisper extra installed, both adapter classes imported. | A developer can install the package and run the model-free example. An import is **not** a real transcription or a real GGUF generation test. |
| **Separate reference application:** Google Pixel 6a (`bluejay`), Android 17, app 0.1.25, with privileged telephony audio access | A live outbound cellular call connected and carried a two-way conversation. The caller interrupted a story and the agent responded to the change of topic. | The larger phone-agent design has been exercised on physical hardware. This is **not** a claim that this Python checkout alone places calls, that the public package was the exact build on that call, or that an ordinary Android install has those privileges. |

The package declares Python 3.11 or newer; the clean-install result above is for 3.12.3. Windows, macOS, other handsets, real-model accuracy, and end-to-end phone latency are not verified by this repository's quickstart. This is a source preview; install it from this checkout, not from PyPI.

## License

Copyright © 2026 PIR8 Software. The original code and documentation are licensed under [AGPL-3.0-only](LICENSE). Commercial use is allowed under the AGPL. For different terms, see [commercial licensing](COMMERCIAL-LICENSE.md). [Branding](TRADEMARKS.md) and [third-party dependencies](THIRD-PARTY-NOTICES.md) are covered separately.
