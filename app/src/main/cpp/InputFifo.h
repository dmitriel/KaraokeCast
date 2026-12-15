// Per-mic jitter buffer. Pure C++ (host-testable, see tests/core_test.cpp); used on the audio thread.
#pragma once

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <vector>

namespace karaoke {

/**
 * Mics (USB especially) deliver audio in bursts that rarely match the speaker's callback size,
 * and on their own clock. The FIFO fills to one mic burst plus one callback ("primed") before it
 * plays, trims itself when it grows (clock drift, hiccups), and re-primes after running dry.
 * For a mic on the speaker's own fast path that costs only a couple of milliseconds.
 */
class InputFifo {
public:
    std::atomic<int64_t> framesIn{0};
    /** Any non-zero sample yet. A real mic is never digitally silent; exact zeros mean a dead path. */
    std::atomic<bool> heard{false};

    void configure(size_t capacityFrames) {
        buf_.assign(std::max<size_t>(capacityFrames, 64), 0.f);
        rd_ = wr_ = count_ = 0;
        primed_ = false;
        framesIn = 0;
        heard = false;
    }

    void push(const int16_t *x, int n) {
        const size_t cap = buf_.size();
        bool nz = false;
        for (int k = 0; k < n; k++) {
            nz |= x[k] != 0;
            buf_[wr_] = x[k] / 32768.f;
            wr_ = (wr_ + 1) % cap;
            if (count_ < cap) count_++;
            else rd_ = (rd_ + 1) % cap; // full: drop the oldest
        }
        if (nz) heard.store(true, std::memory_order_relaxed);
        framesIn.fetch_add(n, std::memory_order_relaxed);
    }

    /** Writes n frames to dst: real audio once primed, zeros while priming or when dry. */
    void pop(float *dst, int n, int micBurst) {
        const size_t want = static_cast<size_t>(n);
        const size_t target = static_cast<size_t>(std::max(micBurst, 1)) + want;
        if (!primed_ && count_ >= target) primed_ = true;
        if (primed_ && count_ > 2 * target + want) drop(count_ - target); // too much delay built up
        size_t got = 0;
        if (primed_) {
            got = std::min(want, count_);
            for (size_t k = 0; k < got; k++) { dst[k] = buf_[rd_]; rd_ = (rd_ + 1) % buf_.size(); }
            count_ -= got;
            if (got < want) { primed_ = false; underruns_++; }
        }
        std::fill(dst + got, dst + n, 0.f);
    }

    size_t buffered() const { return count_; }
    int underruns() const { return underruns_; }

private:
    void drop(size_t n) {
        n = std::min(n, count_);
        rd_ = (rd_ + n) % buf_.size();
        count_ -= n;
    }

    std::vector<float> buf_;
    size_t rd_ = 0, wr_ = 0, count_ = 0;
    bool primed_ = false;
    int underruns_ = 0;
};

} // namespace karaoke
