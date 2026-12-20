# Freeride

Control your Android phone by voice with Gemini, Gemini Live, OpenRouter or Groq. Ask a question about the screen, or let Freeride tap, scroll and type in apps for you. You supply your own provider API key.

**[Download the latest APK](https://github.com/karanmarathe07/Joyride-As-Freeride/releases/latest/download/freeride.apk)** · [Release notes and SHA-256 checksum](https://github.com/karanmarathe07/Joyride-As-Freeride/releases/latest) · [Report an issue](https://github.com/karanmarathe07/Joyride-As-Freeride/issues)

## Get started

You need an ARM64 Android phone running Android 11 or later and an internet connection. Provider quotas and charges may apply.

1. Install `freeride.apk` and open **Joyride Free**, the current Android name for Freeride.
2. Under **Model**, choose a provider and model. Use **Get a free key** to open the provider’s key page, paste your key and tap **Save settings**.
3. Tap **Open Accessibility settings** and enable **Joyride Free Controls**. This lets the app read screen content and perform gestures.
4. For a first test, select **Answer questions only (do not touch the phone)** and save. Tap **Start with voice**, approve the microphone, notification and screen sharing prompts, then ask “What’s on my screen?”
5. To try an action, turn off question-only mode, save and start a new session. Try “Open Settings and find Display.” Tap **Stop** to end a session.

## What your provider receives

During a session, your chosen provider receives screen content and your spoken request. Gemini Live streams screen frames, microphone audio and tool results to Google and plays spoken replies. Close sensitive content before starting, including in question-only mode.

The APK uses manual voice activation. The optional **Hey Joyride** wake word requires a custom Android Porcupine model at `app/src/main/assets/wake/hey_joyride_android.ppn` before building and a Picovoice AccessKey entered under **Wake word**. Neither is included in the published APK.

## Build Freeride

Use JDK 21, Android SDK 37 and Android Build Tools 37.0.0. Set `JAVA_HOME` and `ANDROID_HOME`. On Windows, replace `./gradlew` with `.\gradlew.bat`.

```sh
git clone https://github.com/karanmarathe07/Joyride-As-Freeride.git
cd Joyride-As-Freeride
./gradlew :freeride:testDebugUnitTest :freeride:assembleDebug
```

Install `freeride/build/outputs/apk/debug/freeride-debug.apk` for local testing. The debug package has a separate application ID and can coexist with the release.

For a release, run `./gradlew :freeride:assembleRelease` and sign the unsigned APK in `freeride/build/outputs/apk/release/` with Android SDK Build Tools. Keep the same signing key for updates.

## Project history

Freeride lives in [freeride/](freeride/). The original Joyride client remains in [app/](app/) and uses a separate build and release process.

Based on Joyride by Thomas Dimson and contributors. Distributed under the [MIT License](LICENSE).
