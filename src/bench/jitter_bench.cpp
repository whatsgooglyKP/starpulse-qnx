#ifndef _QNX_SOURCE
#define _QNX_SOURCE
#endif
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

// jitter_bench — Day 1 QNX 8.0 determinism benchmark
//
// Measures *real* on-target timing only:
//   1) Native MsgSend / MsgReceive / MsgReply IPC round-trip latency
//   2) clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME) periodic wakeup jitter
// Both are timestamped with ClockCycles() and reported as min/p50/p95/p99/max
// in microseconds. No synthetic or seeded telemetry is involved.

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstddef>
#include <cstring>
#include <pthread.h>
#include <sched.h>
#include <time.h>
#include <unistd.h>
#include <sys/neutrino.h>

#include "ipc_protocol.hpp"
#include "qnx_timing.hpp"

namespace {

constexpr int kFifoPriority = 20;
constexpr std::size_t kDefaultIpcSamples = 10000;
constexpr std::size_t kDefaultSleepSamples = 5000;
constexpr std::size_t kWarmup = 100;
constexpr long kPeriodNs = 1'000'000L;  // 1 ms

struct ServerArgs {
    int chid;
    volatile bool running;
};

void normalize_timespec(timespec& ts) noexcept {
    while (ts.tv_nsec >= 1000000000L) {
        ts.tv_nsec -= 1000000000L;
        ts.tv_sec += 1;
    }
}

bool set_fifo(pthread_t thread, int priority, const char* label) {
    sched_param param{};
    param.sched_priority = priority;
    const int err = pthread_setschedparam(thread, SCHED_FIFO, &param);
    if (err != 0) {
        std::fprintf(stderr,
                     "jitter_bench: failed to set SCHED_FIFO priority %d on %s: %s\n"
                     "    Run as root on the QNX 8.0 target.\n",
                     priority, label, std::strerror(err));
        return false;
    }
    return true;
}

void* server_thread(void* raw) {
    auto* args = static_cast<ServerArgs*>(raw);
    if (!set_fifo(pthread_self(), kFifoPriority, "server thread")) {
        args->running = false;
        return nullptr;
    }

    for (;;) {
        starpulse::ipc::BenchPing ping{};
        const int rcvid = MsgReceive(args->chid, &ping, sizeof(ping), nullptr);
        if (rcvid == -1) {
            std::fprintf(stderr, "jitter_bench: MsgReceive failed: %s\n",
                         std::strerror(errno));
            break;
        }
        if (rcvid == 0) {
            // Pulse — ignore (none are sent in Day 1 of this bench).
            continue;
        }
        if (ping.header.type == starpulse::ipc::MessageType::kShutdown) {
            MsgReply(rcvid, EOK, nullptr, 0);
            break;
        }

        starpulse::ipc::BenchPong pong{};
        pong.client_cycles = ping.client_cycles;
        pong.server_cycles = starpulse::timing::now_cycles();
        if (MsgReply(rcvid, EOK, &pong, sizeof(pong)) == -1) {
            std::fprintf(stderr, "jitter_bench: MsgReply failed: %s\n",
                         std::strerror(errno));
            break;
        }
    }
    return nullptr;
}

void print_stats(const char* title, const starpulse::timing::Stats& s) {
    std::printf("%s\n", title);
    std::printf("  samples  %zu\n", s.count);
    std::printf("  min      %.3f us\n", s.min_us);
    std::printf("  p50      %.3f us\n", s.p50_us);
    std::printf("  p95      %.3f us\n", s.p95_us);
    std::printf("  p99      %.3f us\n", s.p99_us);
    std::printf("  max      %.3f us\n", s.max_us);
}

void usage(const char* argv0) {
    std::fprintf(stderr,
                 "Usage: %s [--samples N] [--sleep-samples N]\n"
                 "  --samples        IPC round-trip iterations (default %zu)\n"
                 "  --sleep-samples  1 ms clock_nanosleep iterations (default %zu)\n",
                 argv0, kDefaultIpcSamples, kDefaultSleepSamples);
}

}  // namespace

int main(int argc, char** argv) {
    std::size_t ipc_samples = kDefaultIpcSamples;
    std::size_t sleep_samples = kDefaultSleepSamples;

    for (int i = 1; i < argc; ++i) {
        if (std::strcmp(argv[i], "--samples") == 0 && i + 1 < argc) {
            ipc_samples = static_cast<std::size_t>(std::strtoull(argv[++i], nullptr, 10));
        } else if (std::strcmp(argv[i], "--sleep-samples") == 0 && i + 1 < argc) {
            sleep_samples = static_cast<std::size_t>(std::strtoull(argv[++i], nullptr, 10));
        } else if (std::strcmp(argv[i], "-h") == 0 || std::strcmp(argv[i], "--help") == 0) {
            usage(argv[0]);
            return EXIT_SUCCESS;
        } else {
            usage(argv[0]);
            return EXIT_FAILURE;
        }
    }

    if (ipc_samples == 0 || sleep_samples == 0) {
        std::fprintf(stderr, "jitter_bench: sample counts must be > 0\n");
        return EXIT_FAILURE;
    }

    const int chid = ChannelCreate(0);
    if (chid == -1) {
        std::fprintf(stderr, "jitter_bench: ChannelCreate failed: %s\n",
                     std::strerror(errno));
        return EXIT_FAILURE;
    }

    const int coid = ConnectAttach(0, 0, chid, _NTO_SIDE_CHANNEL, 0);
    if (coid == -1) {
        std::fprintf(stderr, "jitter_bench: ConnectAttach failed: %s\n",
                     std::strerror(errno));
        return EXIT_FAILURE;
    }

    ServerArgs args{};
    args.chid = chid;
    args.running = true;

    pthread_attr_t tattr{};
    pthread_attr_init(&tattr);
    pthread_attr_setinheritsched(&tattr, PTHREAD_EXPLICIT_SCHED);
    pthread_attr_setschedpolicy(&tattr, SCHED_FIFO);
    sched_param tparam{};
    tparam.sched_priority = kFifoPriority;
    pthread_attr_setschedparam(&tattr, &tparam);

    pthread_t server{};
    const int rc = pthread_create(&server, &tattr, server_thread, &args);
    pthread_attr_destroy(&tattr);
    if (rc != 0) {
        std::fprintf(stderr,
                     "jitter_bench: pthread_create(SCHED_FIFO) failed: %s\n"
                     "    Run as root on the QNX 8.0 target.\n",
                     std::strerror(rc));
        return EXIT_FAILURE;
    }

    if (!set_fifo(pthread_self(), kFifoPriority, "client thread")) {
        starpulse::ipc::BenchPing quit{};
        quit.header.type = starpulse::ipc::MessageType::kShutdown;
        MsgSend(coid, &quit, sizeof(quit), nullptr, 0);
        pthread_join(server, nullptr);
        return EXIT_FAILURE;
    }

    // Brief settle so the server is RECEIVE-blocked before the first send.
    timespec settle{0, 1000000L};
    nanosleep(&settle, nullptr);

    if (!args.running) {
        pthread_join(server, nullptr);
        return EXIT_FAILURE;
    }

    const std::uint64_t cps = starpulse::timing::cycles_per_sec();
    std::printf("StarPulse QNX  —  Day 1 determinism benchmark\n");
    std::printf("ClockCycles frequency : %llu Hz\n", static_cast<unsigned long long>(cps));
    std::printf("SCHED_FIFO priority   : %d\n", kFifoPriority);
    std::printf("Warmup iterations     : %zu (discarded)\n\n", kWarmup);
    std::fflush(stdout);

    // --- IPC round-trip -------------------------------------------------
    starpulse::timing::StatsCollector ipc_stats;
    ipc_stats.reserve(ipc_samples);

    const std::size_t ipc_total = ipc_samples + kWarmup;
    for (std::size_t i = 0; i < ipc_total; ++i) {
        starpulse::ipc::BenchPing ping{};
        ping.header.type = starpulse::ipc::MessageType::kBenchPing;
        ping.header.payload_bytes = sizeof(ping.client_cycles);
        ping.client_cycles = starpulse::timing::now_cycles();

        starpulse::ipc::BenchPong pong{};
        starpulse::timing::CycleTimer rtt;
        rtt.start();
        if (MsgSend(coid, &ping, sizeof(ping), &pong, sizeof(pong)) == -1) {
            std::fprintf(stderr, "jitter_bench: MsgSend failed: %s\n",
                         std::strerror(errno));
            return EXIT_FAILURE;
        }
        if (i >= kWarmup) {
            ipc_stats.add_us(rtt.elapsed_us());
        }
    }

    print_stats("IPC round-trip  (MsgSend / MsgReceive / MsgReply)",
                ipc_stats.compute());
    std::printf("\n");
    std::fflush(stdout);

    // --- Periodic wakeup jitter -----------------------------------------
    starpulse::timing::StatsCollector sleep_stats;
    sleep_stats.reserve(sleep_samples);

    timespec next{};
    if (clock_gettime(CLOCK_MONOTONIC, &next) != 0) {
        std::fprintf(stderr, "jitter_bench: clock_gettime failed: %s\n",
                     std::strerror(errno));
        return EXIT_FAILURE;
    }

    // First absolute deadline is one period in the future.
    next.tv_nsec += kPeriodNs;
    normalize_timespec(next);

    const double period_us = static_cast<double>(kPeriodNs) / 1000.0;
    const std::size_t sleep_total = sleep_samples + kWarmup;
    std::uint64_t prev_cycles = 0;

    for (std::size_t i = 0; i < sleep_total; ++i) {
        if (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next, nullptr) != 0) {
            std::fprintf(stderr, "jitter_bench: clock_nanosleep failed: %s\n",
                         std::strerror(errno));
            return EXIT_FAILURE;
        }

        const std::uint64_t woke = starpulse::timing::now_cycles();
        if (i > 0) {
            const double interval_us = starpulse::timing::cycles_to_us(woke - prev_cycles);
            const double jitter_us =
                (interval_us > period_us) ? (interval_us - period_us) : (period_us - interval_us);
            if (i >= kWarmup) {
                sleep_stats.add_us(jitter_us);
            }
        }
        prev_cycles = woke;
        next.tv_nsec += kPeriodNs;
        normalize_timespec(next);
    }

    print_stats("Wakeup jitter  (clock_nanosleep 1 ms, TIMER_ABSTIME)",
                sleep_stats.compute());

    starpulse::ipc::BenchPing quit{};
    quit.header.type = starpulse::ipc::MessageType::kShutdown;
    MsgSend(coid, &quit, sizeof(quit), nullptr, 0);
    pthread_join(server, nullptr);

    ConnectDetach(coid);
    ChannelDestroy(chid);
    return EXIT_SUCCESS;
}
