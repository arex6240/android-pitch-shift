#include <jni.h>
#include <android/log.h>
#include <oboe/Oboe.h>
#include <SoundTouch.h>
#include <RateTransposer.h>
#include <signalsmith-stretch.h>
#include "StereoReverb.h"
#include <memory>
#include <vector>
#include <mutex>
#include <cmath>
#include <atomic>
#include <algorithm>
#include <chrono>

#define LOG_TAG "PitchShifterEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::unique_ptr<soundtouch::SoundTouch> sSoundTouch;
static std::unique_ptr<signalsmith::stretch::SignalsmithStretch<float>> sSignalsmith;
static std::shared_ptr<oboe::AudioStream> sOutputStream;
static StereoReverb sReverb;
static int sChannels = 2;
static int sSampleRate = 48000;
static float sCurrentPitch = 0.0f;  // Default 0 semitones
static float sCurrentGain = 1.5f;   // Volume boost
static int sCurrentProfile = 0;     // 0 = Gaming, 1 = Music, 2 = raw bypass
// Gaming can briefly play processed audio 1% faster to shed excess backlog.
// SoundTouch tempo adjustment keeps the requested pitch unchanged.
static bool sGamingCatchUp = false;
static std::mutex sEngineMutex;

// Single-producer/single-consumer FIFO: the capture thread produces processed
// frames and Oboe's real-time callback only copies already prepared samples.
class OutputQueue : public oboe::AudioStreamDataCallback {
public:
    void reset(int sampleRate, int channels, int profile) {
        mChannels = channels;
        mCapacity = static_cast<uint64_t>(sampleRate) * 2; // bounded headroom for capture stalls
        mSamples.assign(mCapacity * channels, 0);
        mRead.store(0);
        mWrite.store(0);
        mUnderruns.store(0);
        mDroppedFrames.store(0);
        mMinAvailable.store(UINT64_MAX);
        mMaxAvailable.store(0);
        mPrimed = false;
        mFlushRequested.store(false);
        setProfile(sampleRate, profile);
    }

    void setProfile(int sampleRate, int profile) {
        // Music processing emits larger batches; retain more safety margin.
        mPrebuffer.store(static_cast<uint64_t>(sampleRate * (profile == 1 ? 0.40 : 0.08)));
    }

    void requestFlush() { mFlushRequested.store(true, std::memory_order_release); }

    void push(const int16_t *input, uint64_t frames) {
        const uint64_t write = mWrite.load(std::memory_order_relaxed);
        const uint64_t read = mRead.load(std::memory_order_acquire);
        const uint64_t count = std::min(frames, mCapacity - (write - read));
        for (uint64_t i = 0; i < count; ++i) {
            const uint64_t slot = ((write + i) % mCapacity) * mChannels;
            for (int c = 0; c < mChannels; ++c) mSamples[slot + c] = input[i * mChannels + c];
        }
        mWrite.store(write + count, std::memory_order_release);
        if (count < frames) mDroppedFrames.fetch_add(frames - count, std::memory_order_relaxed);
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *audioData,
                                          int32_t numFrames) override {
        auto *output = static_cast<int16_t *>(audioData);
        uint64_t read = mRead.load(std::memory_order_relaxed);
        if (mFlushRequested.exchange(false, std::memory_order_acq_rel)) {
            read = mWrite.load(std::memory_order_acquire);
            mRead.store(read, std::memory_order_release);
            mPrimed = false;
        }
        const uint64_t available = mWrite.load(std::memory_order_acquire) - read;
        // Only the callback writes extrema; the worker periodically resets them.
        auto minValue = mMinAvailable.load(std::memory_order_relaxed);
        while (available < minValue && !mMinAvailable.compare_exchange_weak(minValue, available, std::memory_order_relaxed)) {}
        auto maxValue = mMaxAvailable.load(std::memory_order_relaxed);
        while (available > maxValue && !mMaxAvailable.compare_exchange_weak(maxValue, available, std::memory_order_relaxed)) {}
        if (!mPrimed && available >= mPrebuffer.load(std::memory_order_relaxed)) mPrimed = true;
        const uint64_t count = mPrimed ? std::min(available, static_cast<uint64_t>(numFrames)) : 0;
        for (uint64_t i = 0; i < count; ++i) {
            const uint64_t slot = ((read + i) % mCapacity) * mChannels;
            for (int c = 0; c < mChannels; ++c) output[i * mChannels + c] = mSamples[slot + c];
        }
        std::fill(output + count * mChannels, output + numFrames * mChannels, 0);
        mRead.store(read + count, std::memory_order_release);
        if (mPrimed && count < static_cast<uint64_t>(numFrames)) {
            mUnderruns.fetch_add(1, std::memory_order_relaxed);
            mPrimed = false;
        }
        return oboe::DataCallbackResult::Continue;
    }

    uint64_t queuedFrames() const {
        // Called from the producer thread. Read may advance, but never past the
        // write position; load read first to avoid an inconsistent snapshot.
        const auto read = mRead.load(std::memory_order_acquire);
        const auto write = mWrite.load(std::memory_order_acquire);
        return write - read;
    }
    uint64_t takeMinAvailable() {
        const auto result = mMinAvailable.exchange(UINT64_MAX, std::memory_order_relaxed);
        return result == UINT64_MAX ? 0 : result;
    }
    uint64_t takeMaxAvailable() { return mMaxAvailable.exchange(0, std::memory_order_relaxed); }
    uint64_t underruns() const { return mUnderruns.load(std::memory_order_relaxed); }
    uint64_t droppedFrames() const { return mDroppedFrames.load(std::memory_order_relaxed); }
private:
    std::vector<int16_t> mSamples;
    uint64_t mCapacity = 0;
    int mChannels = 2;
    std::atomic<uint64_t> mRead{0}, mWrite{0}, mPrebuffer{0};
    std::atomic<uint64_t> mUnderruns{0}, mDroppedFrames{0};
    std::atomic<uint64_t> mMinAvailable{UINT64_MAX}, mMaxAvailable{0};
    std::atomic<bool> mFlushRequested{false};
    bool mPrimed = false; // callback thread only
};

static OutputQueue sOutputQueue;
static std::chrono::steady_clock::time_point sLastDiagnostics;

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

static void reinitSoundTouchInternal() {
    // Use smoother interpolation and a short anti-alias filter while retaining
    // the low-latency Gaming sequence and playback buffer.
    soundtouch::TransposerBase::setAlgorithm(soundtouch::TransposerBase::CUBIC);
    sSoundTouch = std::make_unique<soundtouch::SoundTouch>();
    sSoundTouch->setSampleRate(static_cast<uint>(sSampleRate));
    sSoundTouch->setChannels(static_cast<uint>(sChannels));
    sSoundTouch->setPitchSemiTones(sCurrentPitch);
    sSoundTouch->setSetting(SETTING_USE_AA_FILTER, 1);
    sSoundTouch->setSetting(SETTING_AA_FILTER_LENGTH, 32);
    sSoundTouch->setSetting(SETTING_USE_QUICKSEEK, 1);
    sSoundTouch->setSetting(SETTING_SEQUENCE_MS, 20);
    sSoundTouch->setSetting(SETTING_SEEKWINDOW_MS, 10);
    sSoundTouch->setSetting(SETTING_OVERLAP_MS, 5);
    LOGI("SoundTouch profile: Gaming (cubic, 32-tap filter, 20ms sequence)");
}

static void reinitProcessorInternal() {
    sSoundTouch.reset();
    sSignalsmith.reset();
    sGamingCatchUp = false;
    if (sCurrentProfile == 1) {
        sSignalsmith = std::make_unique<signalsmith::stretch::SignalsmithStretch<float>>();
        sSignalsmith->presetDefault(sChannels, static_cast<float>(sSampleRate), true);
        sSignalsmith->setTransposeSemitones(sCurrentPitch);
        LOGI("Signalsmith Music initialized: input latency=%d, output latency=%d frames",
             sSignalsmith->inputLatency(), sSignalsmith->outputLatency());
    } else if (sCurrentProfile == 0) {
        reinitSoundTouchInternal();
    }
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_startNativeAudioEngine(
        JNIEnv *env, jobject /* this */, jint sampleRate, jint channels) {

    std::lock_guard<std::mutex> lock(sEngineMutex);
    sChannels = channels;
    sSampleRate = sampleRate;
    sReverb.configure(sampleRate);

    // Initialize the selected processor with its profile settings
    reinitProcessorInternal();

    LOGI("Audio processor initialized: rate=%d, ch=%d, pitch=%.1f st, profile=%d",
         sampleRate, channels, sCurrentPitch, sCurrentProfile);

    sOutputQueue.reset(sampleRate, channels, sCurrentProfile);
    sLastDiagnostics = std::chrono::steady_clock::now();

    // Initialize Oboe output stream in Shared mode with Media usage
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
           ->setDataCallback(&sOutputQueue)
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
    if (sSoundTouch) sSoundTouch->setPitchSemiTones(semitones);
    if (sSignalsmith) sSignalsmith->setTransposeSemitones(semitones);
    LOGI("Native pitch updated to %.1f semitones", semitones);
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_setNativeGain(
        JNIEnv *env, jobject /* this */, jfloat gain) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    sCurrentGain = gain;
    LOGI("Native gain updated to %.2fx", gain);
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_setNativeReverb(
        JNIEnv *, jobject, jboolean enabled, jfloat mix, jfloat lowCut, jfloat highCut) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    sReverb.setMix(mix);
    sReverb.setCuts(lowCut, highCut);
    sReverb.setEnabled(enabled == JNI_TRUE, sSampleRate);
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_setNativeReverbAdvanced(
        JNIEnv *, jobject, jfloat predelay, jfloat decay, jfloat width) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    sReverb.setAdvanced(predelay, decay, width);
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_setNativeProfile(
        JNIEnv *env, jobject /* this */, jint profileId) {
    std::lock_guard<std::mutex> lock(sEngineMutex);
    if (profileId < 0 || profileId > 2 || profileId == sCurrentProfile) return;
    sCurrentProfile = profileId;
    sOutputQueue.setProfile(sSampleRate, profileId);
    if (sOutputStream) {
        reinitProcessorInternal();
        sOutputQueue.requestFlush();
    }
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

    if (!sOutputStream || (sCurrentProfile != 2 && !sSoundTouch && !sSignalsmith)) {
        return;
    }

    // Get input samples (int16)
    jshort *inputSamples = env->GetShortArrayElements(buffer, nullptr);
    if (!inputSamples) return;

    int numSamples = size;
    int numFrames = numSamples / sChannels;

    // Preserve the captured 16-bit PCM exactly, without any DSP or gain.
    if (sCurrentProfile == 2) {
        sOutputQueue.push(reinterpret_cast<const int16_t *>(inputSamples), numFrames);
        env->ReleaseShortArrayElements(buffer, inputSamples, JNI_ABORT);
        return;
    }

    std::vector<int16_t> outputInt16(static_cast<size_t>(numSamples) * 2);
    auto enqueueOutput = [&](const float *samples, int frames) {
        const int count = frames * sChannels;
        for (int i = 0; i < count; i += sChannels) {
            float left = samples[i];
            float right = sChannels > 1 ? samples[i + 1] : left;
            sReverb.process(left, right);
            for (int c = 0; c < sChannels; ++c) {
                const float sample = c == 0 ? left : right;
                const float amplified = sample * sCurrentGain;
                const float processed = std::abs(sCurrentGain - 1.0f) < 0.0001f
                        ? amplified : softSaturate(amplified);
                outputInt16[i + c] = static_cast<int16_t>(std::clamp(processed, -1.0f, 1.0f) * 32767.0f);
            }
        }
        sOutputQueue.push(outputInt16.data(), frames);
    };

    if (sSignalsmith) {
        // Signalsmith expects one float buffer per channel. Equal input/output
        // frame counts preserve the live stream's playback speed.
        std::vector<std::vector<float>> input(sChannels, std::vector<float>(numFrames));
        std::vector<std::vector<float>> output(sChannels, std::vector<float>(numFrames));
        std::vector<float *> inChannels(sChannels), outChannels(sChannels);
        for (int c = 0; c < sChannels; ++c) {
            inChannels[c] = input[c].data();
            outChannels[c] = output[c].data();
            for (int f = 0; f < numFrames; ++f)
                input[c][f] = static_cast<float>(inputSamples[f * sChannels + c]) / 32768.0f;
        }
        sSignalsmith->process(inChannels.data(), numFrames, outChannels.data(), numFrames);
        std::vector<float> interleaved(numSamples);
        for (int f = 0; f < numFrames; ++f)
            for (int c = 0; c < sChannels; ++c) interleaved[f * sChannels + c] = output[c][f];
        enqueueOutput(interleaved.data(), numFrames);
    } else {
        std::vector<float> floatInput(numSamples);
        for (int i = 0; i < numSamples; ++i)
            floatInput[i] = static_cast<float>(inputSamples[i]) / 32768.0f;
        sSoundTouch->putSamples(floatInput.data(), static_cast<uint>(numFrames));
        std::vector<float> floatOutput(static_cast<size_t>(numSamples) * 2);
        uint receivedFrames;
        do {
            receivedFrames = sSoundTouch->receiveSamples(floatOutput.data(), static_cast<uint>(numSamples));
            if (receivedFrames > 0) enqueueOutput(floatOutput.data(), static_cast<int>(receivedFrames));
        } while (receivedFrames > 0);

        // Assess the queue after feeding it, including the latest output burst.
        // Hysteresis limits toggling and the small tempo change preserves pitch.
        const uint64_t queued = sOutputQueue.queuedFrames();
        const uint64_t highWater = static_cast<uint64_t>(sSampleRate) * 120 / 1000;
        const uint64_t lowWater = static_cast<uint64_t>(sSampleRate) * 90 / 1000;
        if (!sGamingCatchUp && queued > highWater) {
            sSoundTouch->setTempo(1.01f);
            sGamingCatchUp = true;
        } else if (sGamingCatchUp && queued < lowWater) {
            sSoundTouch->setTempo(1.0f);
            sGamingCatchUp = false;
        }
    }

    env->ReleaseShortArrayElements(buffer, inputSamples, JNI_ABORT);
    const auto now = std::chrono::steady_clock::now();
    if (now - sLastDiagnostics >= std::chrono::seconds(10)) {
        auto xruns = sOutputStream->getXRunCount();
        LOGI("Audio queue: underruns=%llu droppedFrames=%llu queuedMs=%llu minMs=%llu maxMs=%llu outputXruns=%d catchUp=%d",
             static_cast<unsigned long long>(sOutputQueue.underruns()),
             static_cast<unsigned long long>(sOutputQueue.droppedFrames()),
             static_cast<unsigned long long>(sOutputQueue.queuedFrames() * 1000 / sSampleRate),
             static_cast<unsigned long long>(sOutputQueue.takeMinAvailable() * 1000 / sSampleRate),
             static_cast<unsigned long long>(sOutputQueue.takeMaxAvailable() * 1000 / sSampleRate),
             xruns ? xruns.value() : -1, sGamingCatchUp ? 1 : 0);
        sLastDiagnostics = now;
    }
}

JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_AudioCaptureService_stopNativeAudioEngine(
        JNIEnv *env, jobject /* this */) {

    std::lock_guard<std::mutex> lock(sEngineMutex);
    LOGI("Stopping native audio engine: underruns=%llu droppedFrames=%llu",
         static_cast<unsigned long long>(sOutputQueue.underruns()),
         static_cast<unsigned long long>(sOutputQueue.droppedFrames()));

    if (sOutputStream) {
        sOutputStream->requestStop();
        sOutputStream->close();
        sOutputStream.reset();
    }

    if (sSoundTouch) {
        sSoundTouch->clear();
        sSoundTouch.reset();
    }

    sSignalsmith.reset();
    LOGI("Native audio engine stopped.");
}

} // extern "C"

extern "C" JNIEXPORT jboolean JNICALL
Java_com_realtime_pitchshifter_RoutingService_startEngine(JNIEnv *env, jobject obj, jint rate, jint channels) {
    return Java_com_realtime_pitchshifter_AudioCaptureService_startNativeAudioEngine(env, obj, rate, channels);
}
extern "C" JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_RoutingService_pitchEngine(JNIEnv *env, jobject obj, jfloat pitch) {
    Java_com_realtime_pitchshifter_AudioCaptureService_setNativePitch(env, obj, pitch);
}
extern "C" JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_RoutingService_gainEngine(JNIEnv *env, jobject obj, jfloat gain) {
    Java_com_realtime_pitchshifter_AudioCaptureService_setNativeGain(env, obj, gain);
}
extern "C" JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_RoutingService_profileEngine(JNIEnv *env, jobject obj, jint profile) {
    Java_com_realtime_pitchshifter_AudioCaptureService_setNativeProfile(env, obj, profile);
}
extern "C" JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_RoutingService_reverbEngine(JNIEnv *env, jobject obj, jboolean enabled,
                                                            jfloat mix, jfloat lowCut, jfloat highCut) {
    Java_com_realtime_pitchshifter_AudioCaptureService_setNativeReverb(env, obj, enabled, mix, lowCut, highCut);
}
extern "C" JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_RoutingService_reverbAdvancedEngine(JNIEnv *env, jobject obj,
                                                                    jfloat predelay, jfloat decay, jfloat width) {
    Java_com_realtime_pitchshifter_AudioCaptureService_setNativeReverbAdvanced(env, obj, predelay, decay, width);
}
extern "C" JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_RoutingService_processEngine(JNIEnv *env, jobject obj, jshortArray buffer, jint size) {
    Java_com_realtime_pitchshifter_AudioCaptureService_processAudioBuffer(env, obj, buffer, size);
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_realtime_pitchshifter_RoutingService_isEngineRunning(JNIEnv *env, jobject obj) {
    return Java_com_realtime_pitchshifter_AudioCaptureService_isNativeEngineRunning(env, obj);
}
extern "C" JNIEXPORT void JNICALL
Java_com_realtime_pitchshifter_RoutingService_stopEngine(JNIEnv *env, jobject obj) {
    Java_com_realtime_pitchshifter_AudioCaptureService_stopNativeAudioEngine(env, obj);
}
