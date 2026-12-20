# “Hey Joyride” wake word (optional)

Joyride can optionally listen for **“Hey Joyride”** on the phone with Picovoice’s
Porcupine on-device engine. This feature is off by default. Manual **Start**, the
Quick Settings tile and the home screen widget keep working without it.

## 1. Get a Picovoice AccessKey

1. Sign up or log in at [Picovoice Console](https://console.picovoice.ai/).
2. Copy your **AccessKey** from the console home page.

Put the key in **`local.properties`** at the repository root (this file is
already ignored by Git):

```properties
picovoice.accessKey=YOUR_PICOVOICE_ACCESS_KEY
```

Or set the environment variable **`PICOVOICE_ACCESS_KEY`** for the build. The
environment variable takes precedence. Gradle puts the key into the generated
`BuildConfig.PICOVOICE_ACCESS_KEY` field. Joyride never logs the key and never
writes it to preferences.

## 2. Train and add the “Hey Joyride” model

1. In Picovoice Console, open **Porcupine** and enter the wake phrase
   `Hey Joyride`.
2. Select **Android** as the target platform. Porcupine models are
   platform-specific: a model trained for another platform will not work on Android.
3. Download the generated `.ppn` file and save it as:

   ```
   app/src/main/assets/wake/hey_joyride_android.ppn
   ```

`*.ppn` is ignored by Git. Do not commit the model file or the AccessKey.
Joyride does not ship a substitute phrase and does not simulate detection.

## 3. Build and test

```sh
# Unit tests (including the wake-lifecycle tests with a fake detector)
./gradlew testDebugUnitTest

# Lint and debug APK
./gradlew lintDebug assembleDebug

# Existing JavaScript protocol tests
node --test tests/*.test.mjs
```

Install `app/build/outputs/apk/debug/app-debug.apk` on an ARM64 phone running
Android 13 or later. A debug install is labelled **Joyride Dev**.

## 4. What happens when either file is missing

The app still builds and manual Start, the tile and the widget still work. The
**Listen for Hey Joyride** switch on the Joyride home screen stays off and shows
the missing-key or missing-model message with the exact steps above.

The same check runs at runtime. If the key is rejected or the model cannot be
loaded, the listener stops, the switch returns to off, and Joyride shows the
setup message. It never reports the listener as ready in that case.

## 5. How listening works

- The switch is on the Joyride home screen. Turning it on asks for microphone
  and notification permission when needed. Denial keeps the switch off and shows
  which permission is missing.
- When both permissions are granted, the visible activity starts a microphone-only
  foreground service. Its ongoing notification says **Listening for Hey Joyride**
  and has a **Stop listening** action.
- When “Hey Joyride” is detected, Joyride releases the detector and stops the
  microphone service first, then plays a short chime. If Joyride is visible and
  unlocked, the normal session-start flow begins once. If Joyride is in the
  background or the phone is locked, Joyride posts a tappable **Start Joyride**
  notification instead. Android’s normal unlock and screen-sharing consent steps
  still apply.
- Manual **Start**, the Quick Settings tile, the widget and a wake prompt all use
  the same microphone handoff: the detector is released before the live session
  can take the microphone. The distinct ready tone plays only when the WebRTC
  microphone becomes active.
- When a session ends, or consent is cancelled, Joyride restores listening only
  if the switch is still on and Android permits it. Android 14 does not allow a
  microphone foreground service to start from the background, so if the session
  ends while Joyride is not visible, Joyride shows that opening Joyride resumes
  listening. Opening Joyride restarts the listener.
- Turning the switch off (or tapping **Stop listening**) releases the detector
  and microphone, clears any pending **Start Joyride** notification, and rejects
  late detection callbacks so they cannot start a session.

## 6. Privacy

Idle microphone audio is processed only in memory by Porcupine for wake-word
detection. It is not sent to WebRTC, not sent over the network, not logged and
not written to storage. When a session starts, the detector is released before
WebRTC enables the live microphone.

## 7. Phone checks and measurements

Automated tests cover the lifecycle logic with a fake detector. Real detection
accuracy, latency and battery life need a physical phone with the real
“Hey Joyride” Android `.ppn` and a valid AccessKey:

1. Build with the key and model, install, sign in and enable Joyride Controls.
2. On the home screen, turn on **Listen for Hey Joyride** and grant microphone
   and notification permission. Confirm the ongoing **Listening for Hey
   Joyride** notification and try **Stop listening**.
3. With Joyride visible, say “Hey Joyride”. Confirm one chime and one session
   start with the normal screen-sharing consent. Cancel consent and confirm
   listening resumes.
4. Open another app (and separately lock the phone). Say “Hey Joyride”. Confirm
   one chime and a **Start Joyride** notification. Tap it, unlock normally,
   accept screen sharing, and confirm the distinct ready tone plays only when
   the session shows **Listening**.
5. Repeat a tap twice / say the phrase twice quickly. Confirm only one consent
   prompt and one session start.
6. Tap **Stop**, end a session, and turn listening off. Confirm the microphone
   is released, pending notifications are cleared, and a late detection does
   not start a session.
7. Measure detection rate over 100 attempts in quiet, fan noise, TV speech and
   different distances; measure chime latency from phrase end (target ≤ 500 ms);
   run an eight-hour false-wake trial; compare idle battery drain with listening
   on and off. Report only measured numbers.
