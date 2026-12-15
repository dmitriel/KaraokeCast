// Oboe audio engine for the live voice mixer and the latency test.
//
// One real-time thread does everything: the data callback of the first output ("primary").
// In each callback it:
//   1. reads everything every mic has, without blocking, into that mic's small FIFO
//      (InputFifo.h), which smooths out burst-size and clock differences and trims any backlog,
//   2. mixes them (MixerCore),
//   3. writes the mix to the primary output directly and, without blocking, to every other
//      output.
// There are no hand-off queues between threads. Every stream asks for LowLatency + Exclusive
// (MMAP where the phone supports it). The primary output opens at the device's native rate, and
// every other stream at that rate (Oboe resamples only if a device can't). Oboe's LatencyTuner
// starts each output at its smallest buffer and grows it only after an actual underrun.
#include <android/log.h>
#include <jni.h>
#include <oboe/Oboe.h>
#include <oboe/OboeExtensions.h>

#include <memory>
#include <mutex>
#include <vector>

#include "InputFifo.h"
#include "MixerCore.h"

#define LOG_TAG "KaraokeEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

using namespace oboe;
using karaoke::MixerCore;

namespace {

struct InputSlot {
    std::shared_ptr<AudioStream> stream;
    int requestedId = 0;
    bool shared = false;
    std::atomic<bool> dead{false};
    std::vector<int16_t> pcm;
    std::vector<float> buf;
    karaoke::InputFifo fifo;
};

struct OutputSlot {
    std::shared_ptr<AudioStream> stream;
    int requestedId = 0;
    std::atomic<bool> dead{false};
    std::unique_ptr<LatencyTuner> tuner;
    std::vector<float> buf;
};

class Engine : public AudioStreamDataCallback, public AudioStreamErrorCallback {
public:
    MixerCore core;

    /** Opens all streams (does not start them). Returns the sample rate, or 0 on failure. */
    int open(const std::vector<int> &inIds, const std::vector<bool> &inBt, const std::vector<bool> &inShared,
             const std::vector<int> &outIds) {
        close();
        // Primary output first: it decides the sample rate (device native, no resampling).
        for (size_t o = 0; o < outIds.size() && o < karaoke::kMaxOutputs; o++) {
            auto slot = std::make_unique<OutputSlot>();
            slot->requestedId = outIds[o];
            AudioStreamBuilder b;
            b.setDirection(Direction::Output)
                ->setPerformanceMode(PerformanceMode::LowLatency)
                ->setSharingMode(SharingMode::Exclusive)
                ->setFormat(AudioFormat::Float)
                ->setChannelCount(ChannelCount::Stereo)
                ->setUsage(Usage::Media)
                ->setContentType(ContentType::Music)
                ->setDeviceId(outIds[o])
                ->setErrorCallback(this)
                ->setFormatConversionAllowed(true)
                ->setChannelConversionAllowed(true);
            if (outputs_.empty()) {
                b.setDataCallback(this); // the primary output drives everything
            } else {
                b.setSampleRate(sampleRate_)
                    ->setSampleRateConversionQuality(SampleRateConversionQuality::Medium);
            }
            Result r = b.openStream(slot->stream);
            if (r != Result::OK) {
                LOGW("output %d open failed: %s", outIds[o], convertToText(r));
                if (outputs_.empty()) continue; // try the next one as primary
                slot->stream.reset();
                slot->dead = true;
            } else {
                if (outputs_.empty()) sampleRate_ = slot->stream->getSampleRate();
                slot->tuner = std::make_unique<LatencyTuner>(*slot->stream);
                // The primary callback does all the work: ask Android (ADPF, API 33+) to keep the CPU
                // fast enough for it instead of letting it clock down between bursts.
                if (outputs_.empty()) slot->stream->setPerformanceHintEnabled(true);
                slot->buf.resize(static_cast<size_t>(std::max(slot->stream->getBufferCapacityInFrames(), 4096)) * 2);
                LOGI("output %d -> device %d, %d Hz, burst %d, %s", outIds[o], slot->stream->getDeviceId(),
                     slot->stream->getSampleRate(), slot->stream->getFramesPerBurst(),
                     slot->stream->getSharingMode() == SharingMode::Exclusive ? "exclusive" : "shared");
            }
            outputs_.push_back(std::move(slot));
        }
        if (outputs_.empty() || !outputs_[0]->stream) { close(); return 0; }

        for (size_t i = 0; i < inIds.size() && i < karaoke::kMaxInputs; i++) {
            auto slot = std::make_unique<InputSlot>();
            slot->requestedId = inIds[i];
            slot->shared = i < inShared.size() && inShared[i];
            slot->stream = openInput(inIds[i], inBt[i], slot->shared);
            if (!slot->stream) slot->dead = true;
            inputs_.push_back(std::move(slot));
        }
        bool anyInput = false;
        for (auto &in : inputs_) anyInput |= static_cast<bool>(in->stream);
        if (!anyInput) { close(); return 0; }

        int maxFrames = std::max(outputs_[0]->stream->getBufferCapacityInFrames(), 4096);
        for (auto &in : inputs_) {
            in->pcm.resize(static_cast<size_t>(maxFrames));
            in->buf.assign(static_cast<size_t>(maxFrames), 0.f);
            in->fifo.configure(static_cast<size_t>(std::max(maxFrames * 4, sampleRate_ / 5))); // >= 200 ms
        }
        inPtrs_.resize(inputs_.size());
        core.configure(sampleRate_, static_cast<int>(inputs_.size()), maxFrames);
        return sampleRate_;
    }

    bool start() {
        // Mics first, then the extra outputs, then the primary output whose callback drives it all.
        for (auto &in : inputs_) if (in->stream) in->stream->requestStart();
        for (size_t o = 1; o < outputs_.size(); o++) if (outputs_[o]->stream) outputs_[o]->stream->requestStart();
        running_ = outputs_[0]->stream->requestStart() == Result::OK;
        return running_;
    }

    void close() {
        running_ = false;
        if (!outputs_.empty() && outputs_[0]->stream) outputs_[0]->stream->stop();
        for (auto &o : outputs_) if (o->stream) { o->stream->stop(); o->stream->close(); }
        for (auto &i : inputs_) if (i->stream) { i->stream->stop(); i->stream->close(); }
        outputs_.clear();
        inputs_.clear();
    }

    DataCallbackResult onAudioReady(AudioStream *out, void *audioData, int32_t numFrames) override {
        // 1. Read every mic (non-blocking), dropping stale backlog first.
        for (size_t i = 0; i < inputs_.size(); i++) {
            InputSlot &in = *inputs_[i];
            float *dst = in.buf.data();
            if (in.stream && !in.dead) {
                // Take everything the mic has (never blocks), then play from the FIFO.
                const int cap = static_cast<int>(in.pcm.size());
                for (int guard = 0; guard < 16; guard++) {
                    auto r = in.stream->read(in.pcm.data(), cap, 0);
                    if (!r || r.value() <= 0) break;
                    in.fifo.push(in.pcm.data(), r.value());
                    if (r.value() < cap) break;
                }
                in.fifo.pop(dst, numFrames, in.stream->getFramesPerBurst());
            } else {
                std::fill(dst, dst + numFrames, 0.f);
            }
            inPtrs_[i] = dst;
        }
        // 2. Mix.
        const float *mix = core.process(inPtrs_.data(), numFrames);
        // 3. Primary output directly, others without blocking.
        core.applyOutputGain(0, mix, static_cast<float *>(audioData), numFrames);
        for (size_t o = 1; o < outputs_.size(); o++) {
            OutputSlot &os = *outputs_[o];
            if (!os.stream || os.dead) continue;
            core.applyOutputGain(static_cast<int>(o), mix, os.buf.data(), numFrames);
            os.tuner->tune();
            os.stream->write(os.buf.data(), numFrames, 0); // if full, the rest is dropped
        }
        outputs_[0]->tuner->tune();
        return DataCallbackResult::Continue;
    }

    void onErrorAfterClose(AudioStream *s, Result error) override {
        LOGW("stream closed: %s", convertToText(error));
        for (size_t o = 0; o < outputs_.size(); o++)
            if (outputs_[o]->stream.get() == s) { outputs_[o]->dead = true; if (o == 0) running_ = false; }
        for (auto &in : inputs_)
            if (in->stream.get() == s) in->dead = true;
    }

    /** Packed for Kotlin: [running, sampleRate, masterLevel, clipping, nIn, nOut,
     *  per input: active, level, routedDeviceId, exclusive, secondsReceived, heardSound,
     *  per output: active, routedDeviceId, bufferFrames, xruns, latencyMs, exclusive] */
    std::vector<float> status() {
        std::vector<float> s{running_ ? 1.f : 0.f, static_cast<float>(sampleRate_), core.masterLevel.load(),
                             core.clipping.load() ? 1.f : 0.f, static_cast<float>(inputs_.size()),
                             static_cast<float>(outputs_.size())};
        for (size_t i = 0; i < inputs_.size(); i++) {
            auto &in = *inputs_[i];
            bool ok = in.stream && !in.dead;
            s.push_back(ok ? 1.f : 0.f);
            s.push_back(core.inLevel[i].load());
            s.push_back(ok ? static_cast<float>(in.stream->getDeviceId()) : 0.f);
            s.push_back(ok && in.stream->getSharingMode() == SharingMode::Exclusive ? 1.f : 0.f);
            s.push_back(static_cast<float>(in.fifo.framesIn.load()) / static_cast<float>(sampleRate_));
            s.push_back(in.fifo.heard.load() ? 1.f : 0.f);
        }
        for (auto &op : outputs_) {
            auto &o = *op;
            bool ok = o.stream && !o.dead;
            s.push_back(ok ? 1.f : 0.f);
            s.push_back(ok ? static_cast<float>(o.stream->getDeviceId()) : 0.f);
            s.push_back(ok ? static_cast<float>(o.stream->getBufferSizeInFrames()) : 0.f);
            auto x = ok ? o.stream->getXRunCount() : ResultWithValue<int32_t>(0);
            s.push_back(x ? static_cast<float>(x.value()) : 0.f);
            auto l = ok ? o.stream->calculateLatencyMillis() : ResultWithValue<double>(Result::ErrorClosed);
            s.push_back(l ? static_cast<float>(l.value()) : -1.f);
            s.push_back(ok && o.stream->getSharingMode() == SharingMode::Exclusive ? 1.f : 0.f);
        }
        return s;
    }

    bool running() const { return running_; }

private:
    /** [shared] = skip the exclusive MMAP path (some phones' USB MMAP capture delivers only silence). */
    std::shared_ptr<AudioStream> openInput(int deviceId, bool bluetooth, bool shared) {
        // Voice Performance = low-latency capture with no call-style processing (Android 10+).
        // Bluetooth headset mics need the plain voice-recognition-free Generic path.
        const InputPreset presets[] = {bluetooth ? InputPreset::Generic : InputPreset::VoicePerformance,
                                       InputPreset::Unprocessed, InputPreset::Generic};
        for (InputPreset p : presets) {
            AudioStreamBuilder b;
            b.setDirection(Direction::Input)
                ->setPerformanceMode(PerformanceMode::LowLatency)
                ->setSharingMode(shared ? SharingMode::Shared : SharingMode::Exclusive)
                ->setFormat(AudioFormat::I16)
                ->setChannelCount(ChannelCount::Mono)
                ->setSampleRate(sampleRate_)
                ->setSampleRateConversionQuality(SampleRateConversionQuality::Medium)
                ->setInputPreset(p)
                ->setDeviceId(deviceId)
                ->setErrorCallback(this)
                ->setFormatConversionAllowed(true)
                ->setChannelConversionAllowed(true);
            std::shared_ptr<AudioStream> s;
            // MMAP on/off is process-wide in AAudio: switch it off only while opening this one mic.
            if (shared) OboeExtensions::setMMapEnabled(false);
            Result r = b.openStream(s);
            if (shared) OboeExtensions::setMMapEnabled(true);
            if (r == Result::OK) {
                LOGI("input %d -> device %d, %d Hz, burst %d, preset %d, %s", deviceId, s->getDeviceId(),
                     s->getSampleRate(), s->getFramesPerBurst(), static_cast<int>(p),
                     s->getSharingMode() == SharingMode::Exclusive ? "exclusive" : "shared");
                return s;
            }
        }
        LOGW("input %d: could not open", deviceId);
        return nullptr;
    }

    int sampleRate_ = 48000;
    std::atomic<bool> running_{false};
    std::vector<std::unique_ptr<InputSlot>> inputs_;
    std::vector<std::unique_ptr<OutputSlot>> outputs_;
    std::vector<const float *> inPtrs_;
};

std::mutex gLock; // guards gEngine against concurrent JNI calls (never taken on the audio thread)
std::unique_ptr<Engine> gEngine;

std::vector<int> toInts(JNIEnv *env, jintArray a) {
    std::vector<int> v(static_cast<size_t>(env->GetArrayLength(a)));
    env->GetIntArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
    return v;
}

std::vector<bool> toBools(JNIEnv *env, jbooleanArray a) {
    jsize n = env->GetArrayLength(a);
    std::vector<jboolean> tmp(static_cast<size_t>(n));
    env->GetBooleanArrayRegion(a, 0, n, tmp.data());
    return {tmp.begin(), tmp.end()};
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeOpen(JNIEnv *env, jclass, jintArray inIds, jbooleanArray inBt,
                                                  jbooleanArray inShared, jintArray outIds) {
    std::lock_guard<std::mutex> l(gLock);
    gEngine.reset();
    auto e = std::make_unique<Engine>();
    int sr = e->open(toInts(env, inIds), toBools(env, inBt), toBools(env, inShared), toInts(env, outIds));
    if (sr > 0) gEngine = std::move(e);
    return sr;
}

JNIEXPORT jboolean JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeStart(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> l(gLock);
    return gEngine && gEngine->start();
}

JNIEXPORT void JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeStop(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> l(gLock);
    if (gEngine) gEngine->close();
    gEngine.reset();
}

JNIEXPORT void JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeSetMaster(JNIEnv *, jclass, jfloat gain, jfloat balance, jfloat echo) {
    std::lock_guard<std::mutex> l(gLock);
    if (!gEngine) return;
    gEngine->core.masterGain = gain;
    gEngine->core.masterBalance = balance;
    gEngine->core.echo = echo;
}

JNIEXPORT void JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeSetEq(JNIEnv *, jclass, jfloat bass, jfloat presence, jfloat air,
                                                   jboolean lowCut) {
    std::lock_guard<std::mutex> l(gLock);
    if (!gEngine) return;
    gEngine->core.eqBassDb = bass;
    gEngine->core.eqPresenceDb = presence;
    gEngine->core.eqAirDb = air;
    gEngine->core.lowCut = lowCut;
}

JNIEXPORT void JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeSetInput(JNIEnv *, jclass, jint i, jfloat gain, jfloat balance) {
    std::lock_guard<std::mutex> l(gLock);
    if (!gEngine || i < 0 || i >= karaoke::kMaxInputs) return;
    gEngine->core.inGain[i] = gain;
    gEngine->core.inBalance[i] = balance;
}

JNIEXPORT void JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeSetOutput(JNIEnv *, jclass, jint o, jfloat gain) {
    std::lock_guard<std::mutex> l(gLock);
    if (!gEngine || o < 0 || o >= karaoke::kMaxOutputs) return;
    gEngine->core.outGain[o] = gain;
}

JNIEXPORT jfloatArray JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeStatus(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> l(gLock);
    std::vector<float> s = gEngine ? gEngine->status() : std::vector<float>{0, 0, 0, 0, 0, 0};
    jfloatArray a = env->NewFloatArray(static_cast<jsize>(s.size()));
    env->SetFloatArrayRegion(a, 0, static_cast<jsize>(s.size()), s.data());
    return a;
}

JNIEXPORT void JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeArmTest(JNIEnv *env, jclass, jfloatArray chirp, jint warmup, jint spacing,
                                                     jint count, jint total) {
    std::lock_guard<std::mutex> l(gLock);
    if (!gEngine) return;
    std::vector<float> c(static_cast<size_t>(env->GetArrayLength(chirp)));
    env->GetFloatArrayRegion(chirp, 0, static_cast<jsize>(c.size()), c.data());
    gEngine->core.armTest(c, warmup, spacing, count, total);
}

/** Chirps emitted so far, or -1 when the test recording is complete. */
JNIEXPORT jint JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeTestProgress(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> l(gLock);
    if (!gEngine) return -2;
    if (gEngine->core.testDone()) return -1;
    return gEngine->running() ? gEngine->core.testEmitted() : -2;
}

JNIEXPORT jfloatArray JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeTestCapture(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> l(gLock);
    if (!gEngine || !gEngine->core.testDone()) return env->NewFloatArray(0);
    const auto &c = gEngine->core.capture();
    jfloatArray a = env->NewFloatArray(static_cast<jsize>(c.size()));
    env->SetFloatArrayRegion(a, 0, static_cast<jsize>(c.size()), c.data());
    return a;
}

JNIEXPORT jintArray JNICALL
Java_com_karaokecast_audio_NativeAudio_nativeTestStarts(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> l(gLock);
    if (!gEngine || !gEngine->core.testDone()) return env->NewIntArray(0);
    const auto &s = gEngine->core.starts();
    jintArray a = env->NewIntArray(static_cast<jsize>(s.size()));
    env->SetIntArrayRegion(a, 0, static_cast<jsize>(s.size()), s.data());
    return a;
}

} // extern "C"
