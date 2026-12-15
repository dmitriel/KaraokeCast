// Host-side unit tests for MixerCore (no Android needed):
//   g++ -std=c++17 -O2 -I.. core_test.cpp -o core_test && ./core_test
#include <cassert>
#include <cmath>
#include <cstdio>
#include <deque>
#include <vector>

#include "../InputFifo.h"
#include "../MixerCore.h"

using karaoke::MixerCore;

static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { std::printf("FAIL %s:%d: ", __FILE__, __LINE__); std::printf(__VA_ARGS__); std::printf("\n"); failures++; } } while (0)
static bool near(float a, float b, float tol = 1e-4f) { return std::fabs(a - b) <= tol; }

static void testMixGainBalance() {
    MixerCore c;
    c.configure(48000, 2, 512);
    c.inGain[0] = 0.5f; c.inBalance[0] = -1.f;  // mic 0 fully left
    c.inGain[1] = 0.25f; c.inBalance[1] = 0.5f; // mic 1 half right: L*0.5, R*1
    std::vector<float> a(256, 0.4f), b(256, 0.8f);
    const float *ins[] = {a.data(), b.data()};
    const float *m = c.process(ins, 256);
    // L = 0.4*0.5*1 + 0.8*0.25*0.5 = 0.3 ; R = 0.4*0.5*0 + 0.8*0.25*1 = 0.2
    CHECK(near(m[200], 0.3f) && near(m[201], 0.2f), "mix L=%f R=%f", m[200], m[201]);
}

static void testMasterBalanceAndClip() {
    MixerCore c;
    c.configure(48000, 1, 512);
    c.masterGain = 10.f; c.masterBalance = 1.f; // full right, heavy boost
    std::vector<float> a(256, 0.9f);
    const float *ins[] = {a.data()};
    const float *m = c.process(ins, 256);
    float maxAbs = 0;
    for (int k = 0; k < 512; k++) maxAbs = std::max(maxAbs, std::fabs(m[k]));
    CHECK(maxAbs <= 1.0f, "limiter let through %f", maxAbs);
    CHECK(near(m[2 * 100], 0.f), "left should be silent with balance R, got %f", m[200]);
    CHECK(m[2 * 100 + 1] > 0.95f, "right should be near full scale, got %f", m[201]);
}

static void testRampIsSmooth() {
    MixerCore c;
    c.configure(48000, 1, 512);
    std::vector<float> a(256, 0.5f);
    const float *ins[] = {a.data()};
    c.process(ins, 256);
    c.inGain[0] = 0.f; // sudden change must ramp, not jump
    const float *m = c.process(ins, 256);
    float maxStep = 0;
    for (int k = 1; k < 256; k++) maxStep = std::max(maxStep, std::fabs(m[2 * k] - m[2 * (k - 1)]));
    CHECK(maxStep < 0.01f, "gain change jumped by %f", maxStep);
    CHECK(near(m[2 * 255], 0.f, 0.01f), "ramp should end near 0, got %f", m[510]);
}

static void testEcho() {
    const int sr = 48000;
    MixerCore c;
    c.configure(sr, 1, 512);
    c.echo = 1.f;
    std::vector<float> in(256, 0.f);
    in[0] = 0.5f;
    const float *ins[] = {in.data()};
    std::vector<float> outL;
    for (int blk = 0; blk < 80; blk++) { // > 2 echo periods (2 x 180 ms)
        const float *m = c.process(ins, 256);
        for (int k = 0; k < 256; k++) outL.push_back(m[2 * k]);
        in[0] = 0.f;
    }
    const int d = static_cast<int>(sr * 0.18f);
    CHECK(near(outL[0], 0.5f), "dry impulse %f", outL[0]);
    CHECK(near(outL[d], 0.5f * 0.6f), "first echo at 180 ms: %f", outL[d]);
    CHECK(near(outL[2 * d], 0.5f * 0.45f * 0.6f), "second echo: %f", outL[2 * d]);
    CHECK(near(outL[d / 2], 0.f), "silence between echoes: %f", outL[d / 2]);
}

/**
 * Simulates a perfect loopback cable with a known delay D (output -> input) and variable block
 * sizes, and checks that every chirp lands exactly at start + D in the capture. This pins down
 * the test's timing definition: the measured delay is the voice delay.
 */
static void testLatencyTimeline() {
    const int sr = 48000;
    // D must be at least one block: a real round trip can never be shorter than that.
    for (int D : {400, 1000, 2401, 4801}) {
        MixerCore c;
        c.configure(sr, 1, 1024);
        std::vector<float> chirp(288);
        for (size_t k = 0; k < chirp.size(); k++) chirp[k] = std::sin(0.3f * k) * 0.7f;
        const int total = sr * 3;
        c.armTest(chirp, sr / 2, sr / 2, 4, total);
        std::deque<float> wire(static_cast<size_t>(D), 0.f); // output -> mic, D frames late
        std::vector<float> in(1024);
        int blk = 0;
        while (!c.testDone()) {
            const int n = 96 + (blk++ * 37) % 300; // callback sizes vary
            for (int k = 0; k < n; k++) { in[k] = wire.front(); wire.pop_front(); }
            const float *ins[] = {in.data()};
            const float *m = c.process(ins, n);
            for (int k = 0; k < n; k++) wire.push_back(m[2 * k]);
        }
        const auto &cap = c.capture();
        const auto &st = c.starts();
        CHECK(st.size() == 4 && st[3] > 0, "D=%d: expected 4 chirps", D);
        for (int s : st) {
            bool ok = true;
            for (size_t k = 0; k < chirp.size() && s + D + static_cast<int>(k) < total; k++)
                ok &= near(cap[s + D + k], chirp[k], 1e-6f);
            CHECK(ok, "D=%d: chirp from start %d not found at +%d", D, s, D);
            CHECK(near(cap[s + D - 1], 0.f), "D=%d: chirp arrived early", D);
        }
    }
}

static void testTestModeDoesNotMixMic() {
    MixerCore c;
    c.configure(48000, 1, 512);
    std::vector<float> chirp(10, 0.5f);
    c.armTest(chirp, 100000, 100000, 1, 200000); // first chirp far away
    std::vector<float> loud(256, 0.9f);
    const float *ins[] = {loud.data()};
    const float *m = c.process(ins, 256);
    float maxAbs = 0;
    for (int k = 0; k < 512; k++) maxAbs = std::max(maxAbs, std::fabs(m[k]));
    CHECK(maxAbs == 0.f, "mic leaked into output during test: %f", maxAbs);
}

/** Steady-state output/input amplitude (dB) of a sine at f through the core. */
static float eqResponseDb(float f, float bass, float presence, float air, bool lowCut) {
    MixerCore c;
    const int sr = 48000, n = 480;
    c.configure(sr, 1, n);
    c.eqBassDb = bass; c.eqPresenceDb = presence; c.eqAirDb = air; c.lowCut = lowCut;
    std::vector<float> in(n);
    float peak = 0.f;
    for (int blk = 0; blk < 200; blk++) { // 2 s: long enough to settle at 30 Hz
        for (int k = 0; k < n; k++) in[k] = 0.1f * std::sin(2 * M_PI * f * (blk * n + k) / sr);
        const float *ins[] = {in.data()};
        const float *m = c.process(ins, n);
        if (blk >= 150) for (int k = 0; k < n; k++) peak = std::max(peak, std::fabs(m[2 * k]));
    }
    return 20.f * std::log10(peak / 0.1f);
}

static void testEq() {
    float d;
    d = eqResponseDb(1000, 0, 0, 0, false);
    CHECK(std::fabs(d) < 0.05f, "flat EQ changed level: %f dB", d);
    d = eqResponseDb(2500, 0, 12, 0, false);
    CHECK(std::fabs(d - 12) < 0.3f, "presence +12 at 2.5k gave %f dB", d);
    d = eqResponseDb(100, 0, 12, 0, false);
    CHECK(std::fabs(d) < 1.0f, "presence leaked to 100 Hz: %f dB", d);
    d = eqResponseDb(40, 9, 0, 0, false);
    CHECK(std::fabs(d - 9) < 1.0f, "bass +9 at 40 Hz gave %f dB", d);
    d = eqResponseDb(16000, 0, 0, -9, false);
    CHECK(std::fabs(d + 9) < 1.0f, "air -9 at 16k gave %f dB", d);
    d = eqResponseDb(30, 0, 0, 0, true);
    CHECK(d < -12.f, "low cut only gave %f dB at 30 Hz", d);
    d = eqResponseDb(1000, 0, 0, 0, true);
    CHECK(std::fabs(d) < 0.2f, "low cut touched 1 kHz: %f dB", d);
}

/**
 * A USB mic delivering 480-frame bursts (10 ms) on a slightly faster clock, into a speaker callback
 * of 96 frames: after priming, the output must be continuous (no gaps) and the delay must stay bounded.
 */
static void testFifoUsbBursts() {
    karaoke::InputFifo f;
    f.configure(9600);
    const int sr = 48000, n = 96, burst = 480;
    double micClock = 0; // frames the mic "should" have produced
    int64_t produced = 0, consumed = 0;
    int16_t pcm[burst];
    std::vector<float> out(n);
    int gapsAfterPrime = 0;
    bool primedSeen = false;
    size_t maxBuffered = 0;
    float value = 0.f;
    for (int cb = 0; cb < sr * 10 / n; cb++) { // 10 s
        micClock += n * 1.002; // mic clock 0.2% fast
        while (produced + burst <= micClock) {
            for (int k = 0; k < burst; k++) pcm[k] = 1000; // constant tone: easy to spot gaps
            f.push(pcm, burst);
            produced += burst;
        }
        f.pop(out.data(), n, burst);
        consumed += n;
        for (float v : out) {
            if (v != 0.f) primedSeen = true;
            else if (primedSeen) gapsAfterPrime++;
            value = v;
        }
        maxBuffered = std::max(maxBuffered, f.buffered());
    }
    CHECK(primedSeen && value != 0.f, "fifo never played");
    CHECK(gapsAfterPrime == 0, "fifo had %d silent frames after priming", gapsAfterPrime);
    CHECK(maxBuffered <= static_cast<size_t>(2 * (burst + n) + n + burst), "fifo delay grew to %zu frames", maxBuffered);
    CHECK(f.heard.load(), "fifo did not notice sound");
}

static void testFifoDetectsDigitalSilence() {
    karaoke::InputFifo f;
    f.configure(4800);
    int16_t zeros[480] = {};
    for (int i = 0; i < 50; i++) f.push(zeros, 480);
    CHECK(!f.heard.load() && f.framesIn.load() == 24000, "silence detection wrong");
}

int main() {
    testFifoUsbBursts();
    testFifoDetectsDigitalSilence();
    testEq();
    testMixGainBalance();
    testMasterBalanceAndClip();
    testRampIsSmooth();
    testEcho();
    testLatencyTimeline();
    testTestModeDoesNotMixMic();
    if (failures) { std::printf("%d check(s) failed\n", failures); return 1; }
    std::printf("All MixerCore tests passed\n");
    return 0;
}
