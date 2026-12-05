#pragma once

// Header-only QNX 8.0 timing and jitter helpers.
// Converts ClockCycles() deltas to microseconds via SYSPAGE_ENTRY(qtime)->cycles_per_sec
// and computes min / avg / p50 / p95 / p99 / p99.9 / max over real measured samples.

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <inttypes.h>
#include <sys/neutrino.h>
#include <sys/syspage.h>
#include <vector>

namespace starpulse {
namespace timing {

inline std::uint64_t cycles_per_sec() noexcept {
    return SYSPAGE_ENTRY(qtime)->cycles_per_sec;
}

inline std::uint64_t now_cycles() noexcept {
    return ClockCycles();
}

inline double cycles_to_us(std::uint64_t cycles) noexcept {
    const std::uint64_t cps = cycles_per_sec();
    if (cps == 0) {
        return 0.0;
    }
    return (static_cast<double>(cycles) * 1'000'000.0) / static_cast<double>(cps);
}

class CycleTimer {
public:
    void start() noexcept { start_ = ClockCycles(); }

    std::uint64_t elapsed_cycles() const noexcept {
        return ClockCycles() - start_;
    }

    double elapsed_us() const noexcept { return cycles_to_us(elapsed_cycles()); }

private:
    std::uint64_t start_{0};
};

struct Stats {
    double min_us{0.0};
    double p50_us{0.0};
    double p95_us{0.0};
    double p99_us{0.0};
    double max_us{0.0};
    double avg_us{0.0};
    double p999_us{0.0};
    std::size_t count{0};
};

// Linear-interpolated percentile on a sorted ascending vector. p is in [0, 100].
inline double percentile_sorted(const std::vector<double>& sorted, double p) {
    if (sorted.empty()) {
        return 0.0;
    }
    if (sorted.size() == 1) {
        return sorted.front();
    }
    const double clamped = (p < 0.0) ? 0.0 : (p > 100.0 ? 100.0 : p);
    const double idx = (clamped / 100.0) * static_cast<double>(sorted.size() - 1);
    const auto lo = static_cast<std::size_t>(idx);
    const auto hi = lo + 1;
    if (hi >= sorted.size()) {
        return sorted.back();
    }
    const double frac = idx - static_cast<double>(lo);
    return sorted[lo] * (1.0 - frac) + sorted[hi] * frac;
}

class StatsCollector {
public:
    void reserve(std::size_t n) { samples_us_.reserve(n); }

    void add_us(double us) { samples_us_.push_back(us); }

    void add_cycles(std::uint64_t cycles) { add_us(cycles_to_us(cycles)); }

    std::size_t size() const noexcept { return samples_us_.size(); }

    Stats compute() const {
        Stats out{};
        out.count = samples_us_.size();
        if (samples_us_.empty()) {
            return out;
        }

        std::vector<double> sorted = samples_us_;
        std::sort(sorted.begin(), sorted.end());

        out.min_us = sorted.front();
        out.p50_us = percentile_sorted(sorted, 50.0);
        out.p95_us = percentile_sorted(sorted, 95.0);
        out.p99_us = percentile_sorted(sorted, 99.0);
        out.p999_us = percentile_sorted(sorted, 99.9);
        out.max_us = sorted.back();
        double sum = 0.0;
        for (const double x : sorted) sum += x;
        out.avg_us = sum / static_cast<double>(sorted.size());
        return out;
    }

private:
    std::vector<double> samples_us_{};
};

}  // namespace timing
}  // namespace starpulse
