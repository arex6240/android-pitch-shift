# Real Time Pitch Shifter for Android

An Android app that captures device audio and applies real-time pitch shifting
before playback. The audio engine uses [Oboe](https://github.com/google/oboe) for audio I/O,
[SoundTouch](https://codeberg.org/soundtouch/soundtouch) for Gaming mode, and
[Signalsmith Stretch](https://github.com/Signalsmith-Audio/signalsmith-stretch)
for Music mode.

## Features

- Real-time pitch shifting in semitones
- Device audio capture through Android MediaProjection
- Low-latency native audio processing with Oboe
- Signalsmith Stretch for music and SoundTouch for low-latency gaming
- Native C++ engine exposed to Kotlin through JNI
- Optional stereo room reverb with mix, filtering, and advanced controls

## Requirements

- Android Studio with Android SDK Platform 34
- Android NDK and CMake 3.22.1
- A physical Android device running Android 10 (API 29) or newer
- A device that supports audio playback capture and MediaProjection

The native build fetches SoundTouch 2.3.3 from Codeberg during the first
configuration, and fetches pinned versions of Signalsmith Stretch and Signalsmith
Linear from GitHub. An internet connection is required for the first build.

## Build and run

1. Open this project in Android Studio.
2. Allow Gradle to sync and install the required SDK, NDK, and CMake components.
3. Connect an Android device or start a compatible emulator.
4. Build and run the `app` configuration.
5. Grant microphone, notification, and screen/audio capture permissions when
   prompted.

From a terminal, a debug APK can be built with:

```powershell
.\gradlew.bat assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.

## Room reverb

Enable reverb in the app and adjust **Reverb mix** to blend the effect with the
original signal. Use **Low cut** and **High cut** to shape the reverb's frequency
range. Open **More reverb settings** to enable and adjust:

- **Pre-delay**: time before the reverb begins (0–200 ms).
- **Decay**: how long the reverb tail lasts (0.3–6.0 seconds).
- **Stereo width**: the width of the reverb (0–200%).

Each advanced control has its own switch; when off, the room default is used.
Turning reverb off bypasses the effect.

## Project structure

- `app/src/main/java` - Kotlin activity and foreground audio capture service
- `app/src/main/cpp` - JNI audio engine and native build configuration
- `app/src/main/res` - Android resources

## Notes

Audio capture and playback behavior depends on device manufacturer
restrictions and Android version. The app requests MediaProjection access each
time capture starts and does not include generated build output in version
control.
