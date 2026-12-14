#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <vector>

// A compact stereo Schroeder reverb. Processing is done on the capture worker,
// never on the output callback. Disabled processing is an exact bypass.
class StereoReverb {
    struct Delay {
        std::vector<float> samples;
        size_t pos = 0;
        float filter = 0.0f;
        void configure(int frames) { samples.assign(std::max(1, frames), 0.0f); pos = 0; filter = 0.0f; }
        float comb(float input) {
            const float delayed = samples[pos];
            filter = delayed * 0.75f + filter * 0.25f;
            samples[pos] = input + filter * 0.76f;
            if (++pos == samples.size()) pos = 0;
            return delayed;
        }
        float allpass(float input) {
            const float delayed = samples[pos];
            const float output = delayed - input;
            samples[pos] = input + delayed * 0.5f;
            if (++pos == samples.size()) pos = 0;
            return output;
        }
    };
    std::array<std::array<Delay, 4>, 2> combs;
    std::array<std::array<Delay, 2>, 2> allpasses;
    bool enabled = false;
    float mix = 0.3f;
public:
    void configure(int sampleRate) {
        const int combLengths[] = {1116, 1188, 1277, 1356};
        const int allpassLengths[] = {556, 441};
        for (int c = 0; c < 2; ++c) {
            for (int i = 0; i < 4; ++i)
                combs[c][i].configure((combLengths[i] + c * 23) * sampleRate / 44100);
            for (int i = 0; i < 2; ++i)
                allpasses[c][i].configure((allpassLengths[i] + c * 23) * sampleRate / 44100);
        }
    }
    void setEnabled(bool value, int sampleRate) {
        if (enabled != value) configure(sampleRate); // no stale tail after toggling
        enabled = value;
    }
    void setMix(float value) { mix = std::clamp(value, 0.0f, 1.0f); }
    void process(float &left, float &right) {
        if (!enabled) return;
        const float input = (left + right) * 0.125f;
        float wet[2] = {};
        for (int c = 0; c < 2; ++c) {
            for (auto &comb : combs[c]) wet[c] += comb.comb(input);
            for (auto &allpass : allpasses[c]) wet[c] = allpass.allpass(wet[c]);
        }
        left = left * (1.0f - mix) + wet[0] * mix;
        right = right * (1.0f - mix) + wet[1] * mix;
    }
};
