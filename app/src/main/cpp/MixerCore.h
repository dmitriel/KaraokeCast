// Real-time voice mixer core. Pure C++ with no Android or Oboe dependencies, so it can be
// unit-tested on any machine (see tests/core_test.cpp). Everything here runs on the audio
// callback thread: no locks, no allocation after configure().
#pragma once

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace karaoke {

constexpr int kMaxInputs = 8;
constexpr int kMaxOutputs = 8;

inline float dbToLinear(float db) { return std::pow(10.0f, db / 20.0f); }
inline float leftGain(float bal) { return bal <= 0.f ? 1.f : 1.f - bal; }
inline float rightGain(float bal) { return bal >= 0.f ? 1.f : 1.f + bal; }

/** Transparent below 0.8 FS, smoothly limits above, never exceeds 1.0. */
inline float softClip(float x) {
    float a = std::fabs(x);
    if (a <= 0.8f) return x;
    float y = 0.8f + 0.2f * std::tanh((a - 0.8f) / 0.2f);
    return x < 0 ? -y : y;
}

class MixerCore {
public:
    // ---- parameters: written by the UI thread, read by the audio thread
    std::atomic<float> masterGain{1.f}, masterBalance{0.f}, echo{0.f};
    std::atomic<float> inGain[kMaxInputs], inBalance[kMaxInputs];
    std::atomic<float> outGain[kMaxOutputs];

    // ---- meters: written by the audio thread, read by the UI thread
    std::atomic<float> inLevel[kMaxInputs];
    std::atomic<float> masterLevel{0.f};
    std::atomic<bool> clipping{false};

    MixerCore() {
        for (int i = 0; i < kMaxInputs; i++) { inGain[i] = 1.f; inBalance[i] = 0.f; inLevel[i] = 0.f; }
        for (int o = 0; o < kMaxOutputs; o++) outGain[o] = 1.f;
    }

    /** Allocates everything; call before the audio thread starts. */
    void configure(int sampleRate, int numInputs, int maxFrames) {
        sampleRate_ = sampleRate;
        numInputs_ = std::min(numInputs, kMaxInputs);
        delayLen_ = std::max(1, static_cast<int>(sampleRate * 0.18f)); // 180 ms karaoke echo
        delayL_.assign(delayLen_, 0.f);
        delayR_.assign(delayLen_, 0.f);
        dIdx_ = 0;
        mix_.assign(static_cast<size_t>(maxFrames) * 2, 0.f);
        for (int i = 0; i < kMaxInputs; i++) { curL_[i] = curR_[i] = -1.f; peak_[i] = 0.f; }
        for (int o = 0; o < kMaxOutputs; o++) outCur_[o] = -1.f;
        mL_ = mR_ = -1.f;
        meter_ = 0.f;
        clipHoldFrames_ = 0;
        meterFrames_ = 0;
        test_ = false;
    }

    int sampleRate() const { return sampleRate_; }
    int maxFrames() const { return static_cast<int>(mix_.size() / 2); }

    /**
     * Mixes one block. inputs[i] holds numFrames mono samples of mic i (already padded with
     * silence if the mic had fewer). Returns the stereo mix (interleaved, numFrames frames);
     * the pointer stays valid until the next call.
     */
    const float *process(const float *const *inputs, int numFrames) {
        float *mix = mix_.data();
        std::fill(mix, mix + numFrames * 2, 0.f);
        if (test_) {
            processTest(inputs[0], numFrames);
            return mix;
        }
        for (int i = 0; i < numInputs_; i++) {
            const float g = inGain[i].load(std::memory_order_relaxed);
            const float b = inBalance[i].load(std::memory_order_relaxed);
            const float tL = g * leftGain(b), tR = g * rightGain(b);
            if (curL_[i] < 0) { curL_[i] = tL; curR_[i] = tR; } // first block: no ramp from 0
            const float sL = (tL - curL_[i]) / numFrames, sR = (tR - curR_[i]) / numFrames;
            float peak = 0.f;
            const float *in = inputs[i];
            for (int k = 0; k < numFrames; k++) {
                curL_[i] += sL; curR_[i] += sR;
                const float x = in[k];
                mix[2 * k] += x * curL_[i];
                mix[2 * k + 1] += x * curR_[i];
                peak = std::max(peak, std::fabs(x * g));
            }
            curL_[i] = tL; curR_[i] = tR;
            peak_[i] = std::max(peak, peak_[i] * decay(numFrames));
        }
        // master gain/balance, echo, limiter
        const float g = masterGain.load(std::memory_order_relaxed);
        const float b = masterBalance.load(std::memory_order_relaxed);
        const float tL = g * leftGain(b), tR = g * rightGain(b);
        if (mL_ < 0) { mL_ = tL; mR_ = tR; }
        const float sL = (tL - mL_) / numFrames, sR = (tR - mR_) / numFrames;
        const float e = echo.load(std::memory_order_relaxed);
        const float echoMix = e * 0.6f, feedback = e * 0.45f;
        float peak = 0.f;
        for (int k = 0; k < numFrames; k++) {
            mL_ += sL; mR_ += sR;
            const float xl = mix[2 * k], xr = mix[2 * k + 1];
            const float dl = delayL_[dIdx_], dr = delayR_[dIdx_];
            delayL_[dIdx_] = xl + dl * feedback;
            delayR_[dIdx_] = xr + dr * feedback;
            if (++dIdx_ == delayLen_) dIdx_ = 0;
            const float l = softClip((xl + dl * echoMix) * mL_);
            const float r = softClip((xr + dr * echoMix) * mR_);
            mix[2 * k] = l;
            mix[2 * k + 1] = r;
            peak = std::max(peak, std::max(std::fabs(l), std::fabs(r)));
        }
        mL_ = tL; mR_ = tR;
        updateMeters(peak, numFrames);
        return mix;
    }

    /** dst = src * outGain[o], with a click-free ramp. */
    void applyOutputGain(int o, const float *src, float *dst, int numFrames) {
        const float t = outGain[o].load(std::memory_order_relaxed);
        if (outCur_[o] < 0) outCur_[o] = t;
        const float s = (t - outCur_[o]) / numFrames;
        for (int k = 0; k < numFrames; k++) {
            outCur_[o] += s;
            dst[2 * k] = src[2 * k] * outCur_[o];
            dst[2 * k + 1] = src[2 * k + 1] * outCur_[o];
        }
        outCur_[o] = t;
    }

    // ---------------------------------------------------------------- latency test
    // In test mode the mic is NOT mixed (that would feed back). Instead the block produced for
    // mic samples [pos, pos+n) starts with the chirp, i.e. the chirp stands in for a voice sample
    // at mic index pos. Mic 0 is captured, so the delay = (where the chirp is heard) - pos.

    void armTest(const std::vector<float> &chirp, int warmupFrames, int spacingFrames, int count, int totalFrames) {
        chirp_ = chirp;
        capture_.assign(static_cast<size_t>(totalFrames), 0.f);
        starts_.assign(static_cast<size_t>(count), -1);
        warmup_ = warmupFrames;
        spacing_ = spacingFrames;
        count_ = count;
        emitted_ = 0;
        chirpIdx_ = -1;
        pos_ = 0;
        nextChirp_ = warmupFrames;
        testDone_ = false;
        test_ = true;
    }

    int testEmitted() const { return emitted_.load(); }
    bool testDone() const { return testDone_.load(); }
    const std::vector<float> &capture() const { return capture_; }
    const std::vector<int> &starts() const { return starts_; }

private:
    float decay(int numFrames) const { return std::pow(0.85f, numFrames / (0.004f * sampleRate_)); }

    void updateMeters(float peak, int numFrames) {
        meter_ = std::max(peak, meter_ * decay(numFrames));
        if (peak > 0.85f) clipHoldFrames_ = static_cast<int>(sampleRate_ * 0.6f);
        else clipHoldFrames_ = std::max(0, clipHoldFrames_ - numFrames);
        meterFrames_ += numFrames;
        if (meterFrames_ >= sampleRate_ / 20) { // publish ~20x per second
            meterFrames_ = 0;
            masterLevel.store(meter_, std::memory_order_relaxed);
            clipping.store(clipHoldFrames_ > 0, std::memory_order_relaxed);
            for (int i = 0; i < numInputs_; i++) inLevel[i].store(peak_[i], std::memory_order_relaxed);
        }
    }

    void processTest(const float *mic, int n) {
        float *mix = mix_.data();
        const int total = static_cast<int>(capture_.size());
        if (pos_ < total) {
            const int m = std::min(n, total - pos_);
            std::memcpy(capture_.data() + pos_, mic, sizeof(float) * m);
        }
        if (chirpIdx_ < 0 && emitted_ < count_ && pos_ + n > nextChirp_) {
            chirpIdx_ = 0;
            starts_[emitted_] = pos_;
            emitted_++;
            nextChirp_ += spacing_;
        }
        if (chirpIdx_ >= 0) {
            int k = 0;
            while (k < n && chirpIdx_ < static_cast<int>(chirp_.size())) {
                mix[2 * k] = mix[2 * k + 1] = chirp_[chirpIdx_];
                k++; chirpIdx_++;
            }
            if (chirpIdx_ >= static_cast<int>(chirp_.size())) chirpIdx_ = -1;
        }
        pos_ += n;
        if (pos_ >= total) testDone_ = true;
    }

    int sampleRate_ = 48000;
    int numInputs_ = 0;
    std::vector<float> mix_;
    std::vector<float> delayL_, delayR_;
    int delayLen_ = 1, dIdx_ = 0;
    float curL_[kMaxInputs]{}, curR_[kMaxInputs]{}, peak_[kMaxInputs]{};
    float outCur_[kMaxOutputs]{};
    float mL_ = -1.f, mR_ = -1.f, meter_ = 0.f;
    int clipHoldFrames_ = 0, meterFrames_ = 0;

    bool test_ = false;
    std::vector<float> chirp_, capture_;
    std::vector<int> starts_;
    int warmup_ = 0, spacing_ = 0, count_ = 0, chirpIdx_ = -1, pos_ = 0, nextChirp_ = 0;
    std::atomic<int> emitted_{0};
    std::atomic<bool> testDone_{false};
};

} // namespace karaoke
