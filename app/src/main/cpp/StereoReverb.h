#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <vector>

// Eight-line feedback delay network with input diffusion and damped tails.
// All processing occurs on the capture worker; the disabled path is a bypass.
class StereoReverb {
    struct Delay {
        std::vector<float> data;
        size_t pos = 0;
        float damped = 0, feedback = 0;
        void reset(int n) { data.assign(std::max(1, n), 0.f); pos = 0; damped = 0; }
        float read() const { return data[pos]; }
        void write(float v) { data[pos] = v; if (++pos == data.size()) pos = 0; }
        float diffuse(float in) { float d = read(); float out = d - 0.55f * in; write(in + 0.55f * out); return out; }
    };
    std::array<Delay, 8> lines;
    std::array<std::array<Delay, 2>, 2> diffusion;
    std::array<std::vector<float>, 2> pre;
    size_t prePos = 0;
    int rate = 48000;
    bool enabled = false;
    float mix = 0.3f, lowCut = 0, highCut = 0;
    float lowCoef = 0, highCoef = 0, lowState[2] = {}, highState[2] = {};
    float predelayMs = 0, decaySeconds = 1.8f, width = 1.f;
    void updateFilters() {
        const float pi = 3.14159265358979323846f;
        lowCoef = lowCut > 0 ? 1.f - std::exp(-2.f*pi*lowCut/rate) : 0.f;
        highCoef = highCut > 0 ? 1.f - std::exp(-2.f*pi*std::min(highCut, rate*.49f)/rate) : 0.f;
    }
    void updateDecay() {
        for (auto &line : lines) if (!line.data.empty())
            line.feedback = std::pow(0.001f, float(line.data.size()) / (rate * decaySeconds));
    }
public:
    void configure(int sampleRate) {
        rate = sampleRate;
        const float lengths[] = {29.7f, 37.1f, 41.1f, 43.7f, 53.1f, 59.3f, 67.7f, 79.7f};
        for (int i = 0; i < 8; ++i) lines[i].reset(int(rate * lengths[i] / 1000.f));
        for (int c = 0; c < 2; ++c) {
            diffusion[c][0].reset(int(rate * (c ? .0053f : .0047f)));
            diffusion[c][1].reset(int(rate * (c ? .0083f : .0071f)));
            pre[c].assign(size_t(rate / 5 + 1), 0.f);
        }
        prePos = 0;
        lowState[0]=lowState[1]=highState[0]=highState[1]=0.f;
        updateFilters(); updateDecay();
    }
    void setEnabled(bool value, int sampleRate) { if (enabled != value) configure(sampleRate); enabled = value; }
    void setMix(float value) { mix = std::clamp(value, 0.f, 1.f); }
    void setCuts(float lowHz, float highHz) {
        lowCut=std::clamp(lowHz,0.f,1000.f); highCut=std::clamp(highHz,0.f,20000.f); updateFilters();
    }
    // Negative means the optional control is off, restoring the room default.
    void setAdvanced(float delayMs, float seconds, float stereoWidth) {
        predelayMs = delayMs < 0 ? 0.f : std::clamp(delayMs, 0.f, 200.f);
        decaySeconds = seconds < 0 ? 1.8f : std::clamp(seconds, .3f, 6.f);
        width = stereoWidth < 0 ? 1.f : std::clamp(stereoWidth, 0.f, 2.f);
        updateDecay();
    }
    void process(float &left, float &right) {
        if (!enabled) return;
        float input[2] = {left, right};
        int delay = std::min(int(predelayMs * rate / 1000.f), int(pre[0].size()) - 1);
        for (int c = 0; c < 2; ++c) {
            pre[c][prePos] = input[c];
            input[c] = pre[c][(prePos + pre[c].size() - delay) % pre[c].size()];
            for (auto &stage : diffusion[c]) input[c] = stage.diffuse(input[c]);
        }
        if (++prePos == pre[0].size()) prePos = 0;
        float d[8], sum=0.f;
        for (int i=0;i<8;++i) { d[i]=lines[i].read(); sum+=d[i]; }
        // Householder feedback matrix preserves energy before damping.
        for (int i=0;i<8;++i) {
            float reflected=d[i]-sum*.25f;
            lines[i].damped = reflected*.8f + lines[i].damped*.2f;
            const float injection = ((i & 1) ? input[1] : input[0]) * ((i & 2) ? -.25f : .25f);
            lines[i].write(injection + lines[i].damped * lines[i].feedback);
        }
        float wet[2] = {(d[0]+d[2]-d[4]-d[6])*.35f, (d[1]+d[3]-d[5]-d[7])*.35f};
        const float mid=(wet[0]+wet[1])*.5f, side=(wet[0]-wet[1])*.5f*width;
        wet[0]=mid+side; wet[1]=mid-side;
        for (int c=0;c<2;++c) {
            if (lowCut>0) { lowState[c]+=lowCoef*(wet[c]-lowState[c]); wet[c]-=lowState[c]; }
            if (highCut>0) { highState[c]+=highCoef*(wet[c]-highState[c]); wet[c]=highState[c]; }
        }
        left=left*(1.f-mix)+wet[0]*mix;
        right=right*(1.f-mix)+wet[1]*mix;
    }
};
