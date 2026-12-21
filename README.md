# Freeride

Control your Android phone by voice with Gemini, Gemini Live, OpenRouter or Groq. Ask a question about the screen, or let Freeride tap, scroll and type in apps for you. You supply your own provider API key.

**[Download the latest APK](https://github.com/karanmarathe07/Joyride-As-Freeride/releases/latest/download/freeride.apk)** · [Release notes and SHA-256 checksum](https://github.com/karanmarathe07/Joyride-As-Freeride/releases/latest) · [Report an issue](https://github.com/karanmarathe07/Joyride-As-Freeride/issues)

## Interface preview (v0.2.0)

| Home | Settings menu | App permissions |
| :---: | :---: | :---: |
| ![Joy on the blue Start button with Gemini Live selected](docs/freeride/home.png) | ![Freeride menu with provider, model, voice and privacy settings](docs/freeride/menu.png) | ![Joy surrounded by app icons above the Freeride Controls status](docs/freeride/access.png) |

Tap the provider below **Start** to switch models. Open **•••** to change your API key, review permissions or check for updates.

## Get started

You need an ARM64 phone running Android 11 or later, an internet connection and a provider API key. Provider quotas and charges may apply.

**Updating from v0.1.0?** Install the signed APK over your existing app to keep your settings. Look for **Freeride** in your app drawer.

1. Install `freeride.apk` and open **Freeride**. Drag the blue dot to open the package, then tap **Set up Freeride**.
2. Choose a provider. Tap **Get a free key** to visit its key page, then paste your key and choose a model. For your first session, turn on **Answer questions only** and tap **Continue**.
3. Tap **Open Accessibility settings** and enable **Freeride Controls**. This lets Freeride read the screen and perform gestures. Return to Freeride and finish setup.
4. Tap **Start**, approve the microphone, notification and screen sharing prompts, then ask “What’s on my screen?”
5. Tap **Stop** on the home screen or in the notification to end the session. A floating **Stop** button is also available while listening.

To try an action, open **••• → Privacy & safety**, turn off **Answer questions only** and start a new session. Try “Open Settings and find Display.”

## What your provider receives

During a session, your chosen provider receives screen content and your spoken request. Gemini Live streams screen frames, microphone audio and tool results to Google and plays spoken replies. Close sensitive content before starting, including in question-only mode.

## Offline wake word

Open **••• → Voice & wake word**. Keep **Freeride** or enter a name such as **Nova** and tap **Save name**. The app remembers the name on this device and includes it in future AI sessions.

Enable listening and allow microphone and notification access. Wait for **Listening**, then say **Hey Nova** (or **Hey Freeride** for the default). Approve Android screen sharing when prompted. In the background, tap the wake notification to continue. Use the switch or the listening notification to turn it off.

If the bars move but the phrase is missed, tap **Teach my voice**. Say the phrase twice when prompted, with a pause between repetitions. The app stores two numerical sound patterns locally without saving recordings. Tap **Forget voice** or change the name to remove them. Similar sounds may also activate the listener.

Training returns to normal listening automatically. **Test once without starting** checks a single match and then returns to normal listening. Say the phrase again to start a session.

Freeride bundles the [sherpa-onnx English model](freeride/libs/README.md). Wake detection runs on your phone without a key, network connection or extra download. Listening pauses during sessions. AI sessions still require internet access and your provider key.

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
