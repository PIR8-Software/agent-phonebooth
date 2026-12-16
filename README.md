# Agent Phonebooth

Agent Phonebooth is an Android app that gives an assistant a real phone number for cellular calls and SMS. The handset connects to the carrier; a separate assistant backend decides what to say. Hermes is not required to build the app.

## What you need

- A rooted Android phone with active mobile service and privileged call-audio access. Installing the APK as an ordinary app does not grant that access. The [Magisk packaging tool](android/tools/package_magisk.py) packages a built APK as a privileged system app.
- A reachable backend that speaks the phone WebSocket protocol and issues a device credential. This repo does not supply a hosted assistant or any credentials.
- To build: JDK 17, Android SDK Platform 35 and the included Gradle wrapper. Point `ANDROID_HOME` at your SDK.

## Build and use the phone GUI

```sh
cd android
./gradlew assembleDebug testDebugUnitTest
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. By default the app connects to loopback on the phone. For your own backend, build with `./gradlew assembleDebug -PPHONEBOOTH_WS_URL=wss://phone.example.org/ws/phone`, replacing the example host. Open the app, enter your device credential and tap **Save Credential**, then **Start**. The handset GUI shows bridge status and has a **Stop** button. Never commit a real credential. The browser dashboard is separate and is not included in this release.

## Connecting your own assistant

The [bridge service](android/app/src/main/java/com/agentphonebooth/service/BridgeService.kt) connects over WebSocket with bearer authentication. During a call, it sends captured caller audio to the backend and plays returned audio into the cellular call. The backend handles speech recognition, conversation logic and speech synthesis. Texts travel over the handset’s SMS service. See the [wire models](android/app/src/main/java/com/agentphonebooth/models/Models.kt) and [WebSocket client](android/app/src/main/java/com/agentphonebooth/websocket/WebSocketClient.kt). A generic chatbot URL alone is not a compatible backend.

## Messaging

The bridge tracks each SMS segment and stores receipts across restarts. Sent and delivered are separate states. SMS read receipts are unavailable. A compatible backend can submit a reviewed PDF or UTF-8 text file with a short introduction using carrier MMS. This requires mobile data and carrier support. The app does not upload documents to a public link or split them into SMS messages. MMS is not end-to-end encrypted.

## What has been verified

- **Real phone:** Google Pixel 6a running Android 17, using Tello for an inexpensive line. The full setup carried a two-way cellular conversation and handled an interruption. Two-way SMS was verified in an earlier handset test. Tello is an example, not a requirement; other phone/carrier combinations have not been verified here.
- **Source build:** version 0.1.26. The debug APK matched the installed build byte for byte. All 92 Android unit tests passed. A live SMS received a delivery report. PDF and text attachments passed simulated tests; successful carrier MMS delivery remains unverified.

## License

Original Android code: **GPL-3.0-only**. See [LICENSE](LICENSE), [third-party notices](THIRD_PARTY_NOTICES.md), [branding](TRADEMARKS.md), and [commercial terms](COMMERCIAL-LICENSE.md).
