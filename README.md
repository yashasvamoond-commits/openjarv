# OpenJarvis for Android

A standalone **ARM64 Android app project**, with embedded CPython 3.11 (Chaquopy),
a native chat/settings UI, and a deliberately reduced OpenJarvis mobile backend.
No Termux, separately installed Python, desktop server, or Node runtime is needed.
Cloud inference requires internet and your provider account/API key.

**Status:** debug APK compiled and Android lint passed in [GitHub Actions](https://github.com/yashasvamoond-commits/openjarv/actions/runs/48798503286). Device testing is still pending.

[Download the ARM64 preview APK](https://github.com/yashasvamoond-commits/openjarv/releases/download/android-preview/OpenJarvis-arm64.apk) (approximately 20 MB).
This is not a full port of all upstream agents, tools, server routes or learning
features. See [architecture and limitations](docs/ARCHITECTURE.md).

## What’s new in 0.2.0

- Saved conversations with automatic titles, new/switch/delete chat, and migration of old history.
- Encrypted draft recovery when leaving the app; drafts are retained when offline or missing setup.
- Export the current conversation as a plain text file through Android’s file picker (no storage permission).
- System dark mode, keyboard/system-bar insets, readable spacing and progress indicator.
- Stream UI updates coalesced to avoid flooding the main thread; scrolling stays put when reading older text.
- Provider model presets, reset endpoint on provider change, reveal-key toggle and field-level validation.
- Specific, redacted errors for invalid keys, missing models, quota, timeouts and connectivity.
- Context limited to recent messages within a character budget, input/output guards, partial response persistence.
- Screenshot/recents privacy protection; About/privacy explanation inside the app.

**Updating from 0.1.0:** the first APK used a temporary debug signing key. Android
may refuse an in-place update. Copy any important old chat text and credentials
first; uninstalling the old app erases its private data. Preview builds now cache
the debug signing key for later builds, but cache expiry can still change it.
This is not a production signing/key-backup arrangement.

## Features implemented

- Streaming text chat: OpenAI, Anthropic, Gemini, and custom OpenAI-compatible HTTPS APIs.
- Explicit provider/model selection; custom API base URLs.
- API keys/config encrypted with Android Keystore AES-GCM; backups disabled.
- SQLite chat history and upstream OpenJarvis persistent fact storage in app-private files.
- User-editable persistent memory injected into future prompts.
- Foreground service during requests, ongoing notification, cancellation, and
  activity reattachment after rotation. No exposed localhost server or WebView bridge.
- Vendored, pinned upstream core types/registry and fact store with source provenance.

## Build an APK

On Linux/macOS with **JDK 17**, **Python 3.11**, Android SDK command-line tools,
and normal access to Google Maven, Maven Central, Chaquopy and Gradle distribution servers:

```sh
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
sdkmanager --licenses
sdkmanager 'platforms;android-35' 'build-tools;35.0.0'
cd android
# Alternatively set sdk.dir=/absolute/path/to/android-sdk in local.properties.
./gradlew --no-daemon assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Output: **`android/app/build/outputs/apk/debug/app-debug.apk`** (debug-signed,
installable on Android 8.0+ ARM64 devices; not x86 emulators). To build using
GitHub, push this branch and run the **Android APK** Actions workflow. Once it
succeeds, download `OpenJarvis-arm64-debug` from that run's artifacts. The workflow
also runs Android lint. The preview build and lint completed successfully in the linked run.

For production, use Android Studio → Generate Signed App Bundle / APK, choose
APK, and create/use a private release keystore. Never commit the keystore or
passwords. `assembleRelease` alone produces an **unsigned** APK with this configuration.
Keep the same signing key for updates. The included Gradle 8.9 wrapper is sourced
from gradle/gradle v8.9.0; Gradle is Apache-2.0 licensed.

## First launch

1. Grant notification permission for visible background progress.
2. Open **Settings**, select a provider, enter a current model ID and its API key:
   `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, or `GEMINI_API_KEY`.
3. Leave endpoint empty for the provider default. If using a custom endpoint,
   enter the API **base**, e.g. `https://your-host/v1`, not `/chat/completions`.
   The selected provider protocol determines the appended route. API keys are
   sent to the configured host: only use endpoints you trust.
4. Add optional memory facts, one per line. Send a message.

Custom mode uses OpenAI protocol and `OPENAI_API_KEY` (optional for a trusted
keyless endpoint). Only text chat is supported; no tool calls or media. Switching provider fills a suggested model ID and resets the endpoint; review
the model ID for your account. Chats opens saved conversations. More offers text
export and deletion. Clear all deletes chats and memory but retains credentials. Uninstalling clears all app data and keys.

## Tests and source bundling

```sh
PYTHONPATH=vendor:android/app/src/main/python python -m unittest discover -s tests -v
python scripts/vendor_upstream.py  # fetch and reproduce selected source assets
# Or: python scripts/vendor_upstream.py /path/to/pinned/upstream/checkout
cd android && ./gradlew lintDebug
```

Python modules under `android/app/src/main/python` and `vendor` are automatically
bundled into the APK by Chaquopy; no runtime dependency installation is needed.

## Device acceptance checklist (not yet run)

- Install on ARM64 API 26 and API 35, launch offline, then configure each provider.
- Stream non-ASCII output; rotate/reopen during streaming; inspect persisted history.
- Deny notification permission; background/foreground the app; cancel via notification.
- Simulate invalid key, quota errors, TLS failure, SSE disconnect and airplane mode.
- Clear history/memory, force-stop/relaunch; verify no secrets in logcat/backups.
- Check Android 15 service timeout handling and process-death behavior.

Local GGUF/JNI inference is **not implemented**. You can connect a separately
hosted llama.cpp OpenAI-compatible HTTPS server via custom mode. This does not
provide offline inference inside the APK.
