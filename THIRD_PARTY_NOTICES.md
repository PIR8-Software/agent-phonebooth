# Third-party notices

Agent Phonebooth depends on third-party software. Those components remain under their own licenses; the Agent Phonebooth AGPL/GPL notices do not replace them.

## External call-audio projects

Agent Phonebooth uses GPL-compatible implementation techniques demonstrated by these upstream projects, which can also be installed separately for baseline hardware testing:

- [BCR — Basic Call Recorder](https://github.com/chenxiaolong/BCR), GPL version 3
- [BCP — Basic Call Player](https://github.com/chenxiaolong/BCP), GPL version 3

BCR and BCP are not owned or relicensed by PIR8 Software. If they are distributed with a phone or software bundle, their GPL notices and corresponding-source obligations must be satisfied separately.

Agent Phonebooth's GPL Android call-audio adapter uses implementation techniques demonstrated by:

- BCR commit `d97af05c284ffe8bf8ef0240305b0a0195191432` for privileged
  `VOICE_DOWNLINK`/`AudioRecord` capture; and
- BCP commit `57977e5526b6ad3983d7db9c8a64236e6f1eff15` for telephony output-device
  discovery and `AudioTrack.setPreferredDevice` injection.

The adapted Agent Phonebooth files retain GPL-3.0-only SPDX notices and upstream attribution.

## Android dependencies

The Android build uses Gradle, AndroidX, Material Components, Kotlin coroutines, OkHttp, Moshi, JUnit, and their transitive dependencies. Their exact versions are declared in `android/app/build.gradle.kts` and the Gradle lock/build metadata. Gradle wrapper scripts include their upstream Apache-2.0 notices.

Anyone distributing an APK or device image is responsible for generating and shipping a complete notice/license inventory for the exact resolved dependency versions.

## Python and container dependencies

Python dependencies are declared in:

- `backend/requirements.txt`
- `whisper/requirements.txt`
- `tts/requirements.txt`

They include FastAPI, Uvicorn, Pydantic, HTTPX, WebSockets, PyYAML, faster-whisper, Piper-related packages, and transitive dependencies. Container base images and downloaded speech models also have independent licenses.

Anyone distributing container images or a preconfigured appliance is responsible for preserving the applicable notices and complying with the licenses for the exact packages, base images, models, and voices shipped.

## Brand assets

Agent Phonebooth names and logo files are not third-party open-source assets. They are reserved to PIR8 Software under `TRADEMARKS.md` and are excluded from the software-license grant except where applicable law requires otherwise or written permission is provided.

This file is an overview, not a substitute for an automated software-composition analysis of a release artifact.
