#include <jni.h>
#include <android/log.h>
#include <oboe/Oboe.h>
#include <SoundTouch.h>
#include <RateTransposer.h>
#include <memory>
#include <vector>
#include <mutex>
#include <cmath>

#define LOG_TAG "PitchShifterEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::unique_ptr<soundtouch::SoundTouch> sSoundTouch;
static std::shared_ptr<oboe::AudioStream> sOutputStream;
static int sChannels = 2;
static int sSampleRate = 48000;
static float sCurrentPitch = 0.0f;  // Default 0 semitones
static float sCurrentGain = 1.5f;   // Volume boost
static int sCurrentProfile = 0;     // 0 = Gaming (Low-Latency), 1 = Hi-Fi Music
static uint64_t sTotalFramesProcessed = 0;
static std::mutex sEngineMutex;

// Soft saturation curve:
// Linear below 0.90 threshold to preserve 90% of dynamic range with bit-accurate purity.
// Smoothly compresses extreme peaks above 0.90 with hyperbolic tangent curve to eliminate harsh digital clipping.
static inline float softSaturate(float x) {
    const float threshold = 0.90f;
    if (x > threshold) {
        float excess = x - threshold;
        return threshold + (0.999f - threshold) * std::tanh(excess / (1.0f - threshold));
    } else if (x < -threshold) {
        float excess = -x - threshold;
        return -(threshold + (0.999f - threshold) * std::tanh(excess / (1.0f - threshold)));
    }
    return x;
}

static void applyProfileSettingsInternal() {
    if (!sSoundTouch) return;
    if (sCurrentProfile == 0) {
        // Gaming / Ultra-Low Latency Mode
        sSoundTouch->setSetting(SETTING_USE_AA_FILTER, 0);
        sSoundTouch->setSetting(SETTING_USE_QUICKSEEK, 1);
        sSoundTouch->setSetting(SETTING_SEQUENCE_MS, 20);
        sSoundTouch->setSetting(SETTING_SEEKWINDOW_MS, 10);
        sSoundTouch->setSetting(SETTING_OVERLAP_MS, 5);
        LOGI("SoundTouch profile: Gaming (Ultra-Low Latency, 20ms sequence)");
    } else {
        // Music / Studio High-Fidelity Mode (Maximizing audio quality without latency constraints)
        // 128-tap anti-alias filter: Steepest transition band, zero ultrasonic aliasing.
        // Full-scan quickseek=0: Exhaustive cross-correlation across entire seek window.
        // 100ms sequence: Preserves complete fundamental bass wavelengths (down to 25Hz) and vocal resonance.
        // 28ms seek window: Ample room for optimal phase matching and zero-crossing detection.
        // 20ms overlap: Rich, smooth Hann-window crossfading to eliminate granular roughness.
        sSoundTouch->setSetting(SETTING_USE_AA_FILTER, 1);
        sSoundTouch->setSetting(SETTING_AA_FILTER_LENGTH, 128);
        sSoundTouch->setSetting(SETTING_USE_QUICKSEEK, 0);
        sSoundTouch->setSetting(SETTING_SEQUENCE_MS, 100);
        sSoundTouch->setSetting(SETTING_SEEKWINDOW_MS, 28);
        sSoundTouch->setSetting(SETTING_OVERLAP_MS, 20);
        LOGI("SoundTouch profile: Music (Studio Master Quality: 100ms sequence, 128-tap AA filter, 20ms overlap)");
    }
}

static void reinitSoundTouchInternal() {
    if (sCurrentProfile == 1) {
        // Use 8-tap Kaiser-windowed Shannon sinc interpolation for maximum sample reconstruction accuracy
        soundtouch::TransposerBase::setAlgorithm(soundtouch::TransposerBase::SHANNON);
    } else {
        soundtouch::TransposerBase::setAlgorithm(soundtouch::TransposerBase::LINEAR);
    }

    sSoundTouch = std::make_unique<soundtouch::SoundTouch>();
    sSoundTouch->setSampleRate(static_cast<uint>(sSampleRate));
    sSoundTouch->setChannels(static_cast<uint>(sChannels));
    sSoundTouch->setPitchSemiTones(sCurrentPitch);
    applyProfileSettingsInternal();
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_startNativeAudioEngine(
        JNIEnv *env, jobject /* this */, jint sampleRate, jint channels) {

    std::lock_guard<std::mutex> lock(sEngineMutex);
    sChannels = channels;
    sSampleRate = sampleRate;
    sTotalFramesProcessed = 0;

    // Initialize SoundTouch with algorithm and profile settings
    reinitSoundTouchInternal();

    LOGI("SoundTouch initialized: rate=%d, ch=%d, pitch=%.1f st, profile=%d",
         sampleRate, channels, sCurrentPitch, sCurrentProfile);

    // Initialize Oboe output stream in Shared mode with Media usage
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
           ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
           ->setSharingMode(oboe::SharingMode::Shared)
           ->setFormat(oboe::AudioFormat::I16)
           ->setChannelCount(channels)
           ->setSampleRate(sampleRate)
           ->setUsage(oboe::Usage::Media)
           ->setContentType(oboe::ContentType::Music);

    oboe::Result result = builder.openStream(sOutputStream);
    if (result != oboe::Result::OK) {
        LOGE("Failed to open Oboe stream (Shared AAudio): %s. Falling back to OpenSLES...",
             oboe::convertToText(result));
        builder.setAudioApi(oboe::AudioApi::OpenSLES);
        result = builder.openStream(sOutputStream);
    }

    if (result != oboe::Result::OK) {
        LOGE("Failed to open Oboe stream completely: %s", oboe::convertToText(result));
        sOutputStream.reset();
        return JNI_FALSE;
    }

    result = sOutputStream->requestStart();
    if (result != oboe::Result::OK) {
        LOGE("Failed to start Oboe stream: %s", oboe::convertToText(result));
        sOutputStream->close();
        sOutputStream.reset();
        return JNI_FALSE;
    }

    LOGI("Oboe output stream started successfully (API: %s, Sharing: %s)",
         oboe::convertToText(sOutputStream->getAudioApi()),
         oboe::convertToText(sOutputStream->getSharingMode()));
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_setNativePitch(
        JNIEnv *env, jobject /* this */, jfloat semitones) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    sCurrentPitch = semitones;
    if (sSoundTouch) {
        sSoundTouch->setPitchSemiTones(semitones);
        LOGI("Native pitch updated to %.1f semitones", semitones);
    }
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_setNativeGain(
        JNIEnv *env, jobject /* this */, jfloat gain) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    sCurrentGain = gain;
    LOGI("Native gain updated to %.2fx", gain);
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_setNativeProfile(
        JNIEnv *env, jobject /* this */, jint profileId) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    sCurrentProfile = profileId;
    if (sSoundTouch) {
        reinitSoundTouchInternal();
    }
}

JNIEXPORT jlong JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_getNativeProcessedFrames(
        JNIEnv *env, jobject /* this */) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    return static_cast<jlong>(sTotalFramesProcessed);
}

JNIEXPORT jboolean JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_isNativeEngineRunning(
        JNIEnv *env, jobject /* this */) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    return (sOutputStream && sOutputStream->getState() == oboe::StreamState::Started) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_processAudioBuffer(
        JNIEnv *env, jobject /* this */, jshortArray buffer, jint size) {

    std::lock_guard<std::mutex> lock(sEngineMutex);

    if (!sSoundTouch || !sOutputStream) {
        return;
    }

    // Get input samples (int16)
    jshort *inputSamples = env->GetShortArrayElements(buffer, nullptr);
    if (!inputSamples) return;

    int numSamples = size;
    int numFrames = numSamples / sChannels;

    // Convert int16 to float for SoundTouch
    std::vector<float> floatInput(numSamples);
    for (int i = 0; i < numSamples; i++) {
        floatInput[i] = static_cast<float>(inputSamples[i]) / 32768.0f;
    }

    // Feed into SoundTouch
    sSoundTouch->putSamples(floatInput.data(), static_cast<uint>(numFrames));

    // Drain processed samples from SoundTouch until buffer is empty
    std::vector<float> floatOutput(numSamples * 2);
    std::vector<int16_t> outputInt16(numSamples * 2);

    uint receivedFrames = 0;
    do {
        receivedFrames = sSoundTouch->receiveSamples(
                floatOutput.data(),
                static_cast<uint>(numSamples));

        if (receivedFrames > 0) {
            sTotalFramesProcessed += receivedFrames;
            int totalOutputSamples = static_cast<int>(receivedFrames) * sChannels;

            for (int i = 0; i < totalOutputSamples; i++) {
                // Apply gain and musical soft-saturation limiter to eliminate harsh distortion
                float amplified = floatOutput[i] * sCurrentGain;
                float limited = softSaturate(amplified);
                outputInt16[i] = static_cast<int16_t>(limited * 32767.0f);
            }

            // Write to Oboe output stream
            auto writeResult = sOutputStream->write(
                    outputInt16.data(),
                    static_cast<int32_t>(receivedFrames),
                    100000000LL); // 100ms timeout
            if (!writeResult) {
                LOGE("Oboe write error: %s", oboe::convertToText(writeResult.error()));
            }
        }
    } while (receivedFrames > 0);

    env->ReleaseShortArrayElements(buffer, inputSamples, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_stopNativeAudioEngine(
        JNIEnv *env, jobject /* this */) {

    std::lock_guard<std::mutex> lock(sEngineMutex);
    LOGI("Stopping native audio engine...");

    if (sOutputStream) {
        sOutputStream->requestStop();
        sOutputStream->close();
        sOutputStream.reset();
    }

    if (sSoundTouch) {
        sSoundTouch->clear();
        sSoundTouch.reset();
    }

    LOGI("Native audio engine stopped.");
}

} // extern "C"
