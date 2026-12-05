#ifndef _QNX_SOURCE
#define _QNX_SOURCE
#endif
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

// rt_path_bench — static benchmark of StarPulse's highest-priority path on
// QNX 8.0. No car, dish or phone needed (the /dev reads are skipped if the
// resource managers aren't running).
//
// It runs, at the same priorities the services use (rt_sched.hpp):
//   1. timer pulse wake-up at SCHED_FIFO 18, 250 ms period (outage_monitor's
//      real loop: timer_create + SIGEV_PULSE + MsgReceivePulse)
//   2. the same at a 1 ms period, for statistics
//   3. pulse hand-off, sender SCHED_FIFO 19 -> receiver SCHED_FIFO 18
//      (starlink_rm's data-ready MsgSendPulse to outage_monitor)
//   4. MsgSend/MsgReceive/MsgReply round trip from SCHED_FIFO 18 to a server
//      thread created at the default priority, and the priority that server
//      actually ran at (client-driven priority inheritance)
//   5. open/read/close of /dev/starlink and /dev/vehicle from SCHED_FIFO 18,
//      exactly like outage_monitor's tick (MsgSend to the resource managers)
//   6. 1 ms timer wake-up with N busy SCHED_OTHER threads at priority 10:
//      first with the measuring thread also SCHED_OTHER 10 (baseline), then
//      at SCHED_FIFO 18 (what StarPulse uses)
//
// Wake-up latency = time the thread runs - the timer's ideal expiry (both
// CLOCK_MONOTONIC). "missed" = timer periods that passed with no wake-up
// (the thread was more than one full period late). Everything is measured;
// nothing is simulated. Run as root for SCHED_FIFO; otherwise it still runs
// and says the priority wasn't granted.
//
// Honesty note: QNX here runs in a VirtualBox VM and Windows schedules the
// VM, so these are QNX-in-VM numbers, not a hard real-time guarantee.
//
// Usage:
//   rt_path_bench [--samples 2000] [--slow-samples 40] [--period-us 1000]
//                 [--rt-prio 18] [--sender-prio 19] [--load-threads <ncpu>]
//                 [--load-prio 10] [--dev-samples 500] [--skip-slow]
//                 [--skip-load] [--starlink /dev/starlink]
//                 [--vehicle /dev/vehicle] [--json]

#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include <fcntl.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <time.h>
#include <unistd.h>
#include <sys/neutrino.h>
#include <sys/syspage.h>

#include "ipc_protocol.hpp"
#include "qnx_timing.hpp"
#include "rt_sched.hpp"

namespace {

namespace tmg = starpulse::timing;
namespace rt = starpulse::rt;
namespace ipc = starpulse::ipc;

struct Options {
    std::size_t samples = 2000;
    std::size_t slow_samples = 40;
    long period_us = 1000;
    int rt_prio = rt::kPrioMonitorLoop;
    int sender_prio = rt::kPrioStarlinkPoller;
    int load_threads = 0;  // 0 = number of online CPUs
    int load_prio = rt::kPrioDefault;
    std::size_t dev_samples = 500;
    bool skip_slow = false;
    bool skip_load = false;
    bool json = false;
    std::string starlink_path = "/dev/starlink";
    std::string vehicle_path = "/dev/vehicle";
};

Options g_opt;
constexpr std::size_t kWarmup = 5;
constexpr long kSlowPeriodUs = 250000;

struct Row {
    std::string test;
    std::string sched;  // what the measuring thread really ran at
    tmg::Stats st;
    long missed = -1;   // -1 = not applicable
    std::string note;
    bool skipped = false;
};

std::vector<Row> g_rows;

std::uint64_t mono_ns() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<std::uint64_t>(ts.tv_sec) * 1000000000ULL +
           static_cast<std::uint64_t>(ts.tv_nsec);
}

timespec ns_to_ts(std::uint64_t ns) {
    timespec ts{};
    ts.tv_sec = static_cast<time_t>(ns / 1000000000ULL);
    ts.tv_nsec = static_cast<long>(ns % 1000000000ULL);
    return ts;
}

std::string self_desc() { return rt::describe(rt::self_sched()); }

// Put the calling (main) thread at policy/prio; returns a note if refused.
std::string become(int policy, int prio) {
    const int rc = rt::set_self(policy, prio);
    if (rc == EOK) return "";
    return std::string(rt::policy_name(policy)) + " " + std::to_string(prio) + " not granted (" +
           std::strerror(rc) + ")";
}

// ------------------------------------------------------------ timer pulse wake-up

Row timer_pulse_test(const std::string& name, long period_us, std::size_t samples, int pulse_prio) {
    Row row;
    row.test = name;
    row.sched = self_desc();
    const int chid = ChannelCreate(0);  // no _NTO_CHF_FIXED_PRIORITY
    if (chid == -1) {
        row.skipped = true;
        row.note = std::string("ChannelCreate: ") + std::strerror(errno);
        return row;
    }
    const int coid = ConnectAttach(0, 0, chid, _NTO_SIDE_CHANNEL, 0);
    struct sigevent ev;
    std::memset(&ev, 0, sizeof(ev));
    SIGEV_PULSE_INIT(&ev, coid, pulse_prio, ipc::kPulseHeartbeat, 0);
    timer_t timer_id{};
    if (coid == -1 || timer_create(CLOCK_MONOTONIC, &ev, &timer_id) == -1) {
        row.skipped = true;
        row.note = std::string("timer setup: ") + std::strerror(errno);
        if (coid != -1) ConnectDetach(coid);
        ChannelDestroy(chid);
        return row;
    }
    const std::uint64_t period_ns = static_cast<std::uint64_t>(period_us) * 1000ULL;
    const std::uint64_t t0 = mono_ns() + period_ns;
    itimerspec its{};
    its.it_value = ns_to_ts(t0);
    its.it_interval = ns_to_ts(period_ns);
    if (timer_settime(timer_id, TIMER_ABSTIME, &its, nullptr) == -1) {
        row.skipped = true;
        row.note = std::string("timer_settime: ") + std::strerror(errno);
        timer_delete(timer_id);
        ConnectDetach(coid);
        ChannelDestroy(chid);
        return row;
    }

    tmg::StatsCollector c;
    c.reserve(samples);
    long missed = 0;
    std::uint64_t prev_idx = 0;
    bool have_prev = false;
    std::size_t wakes = 0;
    while (c.size() < samples) {
        struct _pulse p;
        std::memset(&p, 0, sizeof(p));
        if (MsgReceivePulse(chid, &p, sizeof(p), nullptr) == -1) {
            if (errno == EINTR) continue;
            row.note = std::string("MsgReceivePulse: ") + std::strerror(errno);
            break;
        }
        const std::uint64_t now = mono_ns();
        if (p.code != ipc::kPulseHeartbeat || now < t0) continue;
        // Most recent ideal expiry at or before now.
        const std::uint64_t idx = (now - t0) / period_ns;
        if (have_prev && idx <= prev_idx) continue;  // queued backlog pulse
        if (have_prev && idx > prev_idx + 1) {
            if (wakes >= kWarmup) missed += static_cast<long>(idx - prev_idx - 1);
        }
        have_prev = true;
        prev_idx = idx;
        const std::uint64_t lat_ns = now - (t0 + idx * period_ns);
        if (wakes++ >= kWarmup) c.add_us(static_cast<double>(lat_ns) / 1000.0);
    }
    timer_delete(timer_id);
    ConnectDetach(coid);
    ChannelDestroy(chid);
    row.st = c.compute();
    row.missed = missed;
    return row;
}

// ------------------------------------------------------------ pulse hand-off

struct HandoffArgs {
    int coid;
    std::size_t count;
    long period_us;
    int pulse_prio;
    std::string sched;
    std::string error;
    std::atomic<bool> done{false};
};

void* handoff_sender(void* arg) {
    auto* a = static_cast<HandoffArgs*>(arg);
    const rt::SchedInfo me = rt::self_sched();
    a->sched = rt::describe(me);
    // Same rule as starlink_rm: a pulse never outranks its sender.
    int prio = a->pulse_prio;
    if (me.ok() && me.priority < prio) prio = me.priority;
    std::uint64_t next = mono_ns();
    for (std::size_t i = 0; i < a->count; ++i) {
        next += static_cast<std::uint64_t>(a->period_us) * 1000ULL;
        const timespec ts = ns_to_ts(next);
        while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, nullptr) == EINTR) {
        }
        const std::uint32_t stamp = static_cast<std::uint32_t>(ClockCycles());
        if (MsgSendPulse(a->coid, prio, ipc::kPulseDishSampleReady, static_cast<int>(stamp)) == -1) {
            a->error = std::string("MsgSendPulse: ") + std::strerror(errno);
            break;
        }
    }
    MsgSendPulse(a->coid, prio, ipc::kPulseHeartbeat, 0);  // end marker
    a->done = true;
    return nullptr;
}

Row pulse_handoff_test(std::size_t samples) {
    Row row;
    row.test = "pulse hand-off  FIFO " + std::to_string(g_opt.sender_prio) + " -> " +
               std::to_string(g_opt.rt_prio);
    row.sched = self_desc();
    const int chid = ChannelCreate(0);
    const int coid = chid == -1 ? -1 : ConnectAttach(0, 0, chid, _NTO_SIDE_CHANNEL, 0);
    if (coid == -1) {
        row.skipped = true;
        row.note = std::string("channel: ") + std::strerror(errno);
        if (chid != -1) ChannelDestroy(chid);
        return row;
    }
    HandoffArgs args;
    args.coid = coid;
    args.count = samples + kWarmup;
    args.period_us = g_opt.period_us;
    args.pulse_prio = g_opt.rt_prio;
    pthread_t th{};
    if (rt::create_thread(&th, "bench_sender", handoff_sender, &args, SCHED_FIFO, g_opt.sender_prio,
                          false, "rt_path_bench") != EOK) {
        row.skipped = true;
        row.note = "pthread_create failed";
        ConnectDetach(coid);
        ChannelDestroy(chid);
        return row;
    }
    tmg::StatsCollector c;
    c.reserve(samples);
    std::size_t got = 0;
    for (;;) {
        struct _pulse p;
        std::memset(&p, 0, sizeof(p));
        // Kernel timeout so a failed sender can never hang the bench.
        const std::uint64_t timeout_ns = 2000000000ULL;
        TimerTimeout(CLOCK_MONOTONIC, _NTO_TIMEOUT_RECEIVE, nullptr, &timeout_ns, nullptr);
        if (MsgReceivePulse(chid, &p, sizeof(p), nullptr) == -1) {
            if (errno == EINTR) continue;
            if (errno == ETIMEDOUT && !args.done) continue;
            if (errno != ETIMEDOUT) row.note = std::string("MsgReceivePulse: ") + std::strerror(errno);
            break;
        }
        const std::uint32_t now32 = static_cast<std::uint32_t>(ClockCycles());
        if (p.code == ipc::kPulseHeartbeat) break;
        if (p.code != ipc::kPulseDishSampleReady) continue;
        const std::uint32_t d = now32 - static_cast<std::uint32_t>(p.value.sival_int);
        if (got++ >= kWarmup) c.add_cycles(d);
    }
    pthread_join(th, nullptr);
    ConnectDetach(coid);
    ChannelDestroy(chid);
    row.st = c.compute();
    row.note = "sender ran " + args.sched + (args.error.empty() ? "" : "; " + args.error);
    return row;
}

// ------------------------------------------------------------ MsgSend round trip

struct ServerArgs {
    int chid;
    int created_prio = -1;
    int max_seen = -1;
    int min_seen = 1 << 30;
};

void* rtt_server(void* arg) {
    auto* a = static_cast<ServerArgs*>(arg);
    a->created_prio = rt::self_sched().priority;
    for (;;) {
        ipc::BenchPing msg{};
        const rcvid_t rcvid = MsgReceive(a->chid, &msg, sizeof(msg), nullptr);
        if (rcvid == -1) {
            if (errno == EINTR) continue;
            return nullptr;
        }
        if (rcvid == 0) continue;  // pulse
        // Priority this thread is running at *while serving* the client.
        const rt::SchedInfo now = rt::self_sched();
        if (now.cur_priority > a->max_seen) a->max_seen = now.cur_priority;
        if (now.cur_priority < a->min_seen) a->min_seen = now.cur_priority;
        if (msg.header.type == ipc::MessageType::kShutdown) {
            MsgReply(rcvid, EOK, nullptr, 0);
            return nullptr;
        }
        ipc::BenchPong pong{};
        pong.client_cycles = msg.client_cycles;
        pong.server_cycles = ClockCycles();
        MsgReply(rcvid, EOK, &pong, sizeof(pong));
    }
}

Row msgsend_test(int chid, ServerArgs& server, std::size_t samples, bool& server_stopped) {
    server_stopped = false;
    Row row;
    row.test = "MsgSend/Reply round trip";
    row.sched = self_desc();
    const int coid = ConnectAttach(0, 0, chid, _NTO_SIDE_CHANNEL, 0);
    if (coid == -1) {
        row.skipped = true;
        row.note = std::string("ConnectAttach: ") + std::strerror(errno);
        return row;
    }
    tmg::StatsCollector c;
    c.reserve(samples);
    for (std::size_t i = 0; i < samples + kWarmup; ++i) {
        ipc::BenchPing ping{};
        ping.header.type = ipc::MessageType::kBenchPing;
        ping.header.payload_bytes = sizeof(ping.client_cycles);
        ping.client_cycles = ClockCycles();
        ipc::BenchPong pong{};
        tmg::CycleTimer t;
        t.start();
        if (MsgSend(coid, &ping, sizeof(ping), &pong, sizeof(pong)) == -1) {
            row.note = std::string("MsgSend: ") + std::strerror(errno);
            break;
        }
        if (i >= kWarmup) c.add_us(t.elapsed_us());
    }
    ipc::BenchPing quit{};
    quit.header.type = ipc::MessageType::kShutdown;
    server_stopped = MsgSend(coid, &quit, sizeof(quit), nullptr, 0) != -1;
    ConnectDetach(coid);
    row.st = c.compute();
    if (row.note.empty()) {
        row.note = "server created at prio " + std::to_string(server.created_prio) +
                   ", ran at " + std::to_string(server.min_seen) + ".." +
                   std::to_string(server.max_seen) + " while serving";
        if (server.max_seen > server.created_prio) {
            row.note += " = client-driven priority inheritance";
        }
    }
    return row;
}

// ------------------------------------------------------------ /dev reads

Row device_read_test(const std::string& path, std::size_t samples) {
    Row row;
    row.test = "read " + path + "  open/read/close";
    row.sched = self_desc();
    const int probe = open(path.c_str(), O_RDONLY);
    if (probe < 0) {
        row.skipped = true;
        row.note = std::string("skipped: ") + std::strerror(errno) + " (resource manager not running?)";
        return row;
    }
    close(probe);
    tmg::StatsCollector c;
    c.reserve(samples);
    std::size_t bytes = 0;
    char buf[4096];
    for (std::size_t i = 0; i < samples + kWarmup; ++i) {
        tmg::CycleTimer t;
        t.start();
        const int fd = open(path.c_str(), O_RDONLY);
        if (fd < 0) {
            row.note = std::string("open: ") + std::strerror(errno);
            break;
        }
        std::size_t total = 0;
        for (;;) {
            const ssize_t n = read(fd, buf, sizeof(buf));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            total += static_cast<std::size_t>(n);
        }
        close(fd);
        if (i >= kWarmup) c.add_us(t.elapsed_us());
        bytes = total;
        // 1 ms between reads so the resource managers' own threads breathe.
        timespec gap{0, 1000000L};
        nanosleep(&gap, nullptr);
    }
    row.st = c.compute();
    if (row.note.empty()) row.note = std::to_string(bytes) + "-byte document";
    return row;
}

// ------------------------------------------------------------ background load

std::atomic<bool> g_load_stop{false};

void* busy_main(void*) {
    volatile std::uint64_t x = 0;
    while (!g_load_stop.load(std::memory_order_relaxed)) {
        x = x + 1;
    }
    return nullptr;
}

std::vector<pthread_t> start_load(int n) {
    g_load_stop = false;
    std::vector<pthread_t> th;
    for (int i = 0; i < n; ++i) {
        pthread_t t{};
        if (rt::create_thread(&t, "bench_busy", busy_main, nullptr, SCHED_OTHER, g_opt.load_prio,
                              false, "rt_path_bench") == EOK) {
            th.push_back(t);
        }
    }
    return th;
}

void stop_load(std::vector<pthread_t>& th) {
    g_load_stop = true;
    for (pthread_t t : th) pthread_join(t, nullptr);
    th.clear();
}

// ------------------------------------------------------------ output

std::string fmt_us(double v) {
    char b[32];
    if (v >= 100000.0) {
        std::snprintf(b, sizeof(b), "%.0f", v);
    } else if (v >= 100.0) {
        std::snprintf(b, sizeof(b), "%.1f", v);
    } else {
        std::snprintf(b, sizeof(b), "%.2f", v);
    }
    return b;
}

std::string json_escape(const std::string& s) {
    std::string o;
    for (const char ch : s) {
        if (ch == '"' || ch == '\\') {
            o += '\\';
            o += ch;
        } else if (static_cast<unsigned char>(ch) < 0x20) {
            o += ' ';
        } else {
            o += ch;
        }
    }
    return o;
}

void print_table(std::uint64_t cps, long tick_ns, int cpus, bool rt_ok) {
    std::printf("\nStarPulse QNX rt_path_bench (QNX-in-VM numbers; VirtualBox/Windows schedules the VM)\n");
    std::printf("ClockCycles %llu Hz | kernel tick (ClockPeriod) %ld us | CPUs %d | SCHED_FIFO %s\n",
                static_cast<unsigned long long>(cps), tick_ns / 1000, cpus,
                rt_ok ? "granted" : "NOT granted (run as root)");
    std::printf("All times in microseconds. %zu warm-up samples dropped per test.\n\n", kWarmup);
    std::printf("%-44s %6s %9s %9s %9s %9s %9s %9s %6s\n", "test", "n", "min", "avg", "p50", "p99",
                "p99.9", "max", "missed");
    std::printf("%s\n", std::string(44 + 7 + 6 * 10 + 7, '-').c_str());
    for (const Row& r : g_rows) {
        if (r.skipped || r.st.count == 0) {
            std::printf("%-44s %6s  %s\n", r.test.c_str(), "-", r.note.c_str());
            continue;
        }
        std::printf("%-44s %6zu %9s %9s %9s %9s %9s %9s %6s\n", r.test.c_str(), r.st.count,
                    fmt_us(r.st.min_us).c_str(), fmt_us(r.st.avg_us).c_str(),
                    fmt_us(r.st.p50_us).c_str(), fmt_us(r.st.p99_us).c_str(),
                    fmt_us(r.st.p999_us).c_str(), fmt_us(r.st.max_us).c_str(),
                    r.missed < 0 ? "-" : std::to_string(r.missed).c_str());
    }
    std::printf("\nNotes:\n");
    for (const Row& r : g_rows) {
        if (r.skipped || r.st.count == 0) continue;
        std::printf("  %-44s ran %s%s%s\n", r.test.c_str(), r.sched.c_str(),
                    r.note.empty() ? "" : "; ", r.note.c_str());
    }
    std::printf("  wake-up latency = run time - ideal timer expiry; missed = whole periods with no wake-up.\n");
    std::printf("  A latency floor near the kernel tick is timer granularity, not scheduling delay.\n");
}

void print_json(std::uint64_t cps, long tick_ns, int cpus, bool rt_ok) {
    std::printf("{\"bench\":\"rt_path_bench\",\"environment\":\"QNX 8.0 in a VirtualBox VM\"");
    std::printf(",\"cycles_per_sec\":%llu,\"clock_period_ns\":%ld,\"cpus\":%d,\"sched_fifo_granted\":%s",
                static_cast<unsigned long long>(cps), tick_ns, cpus, rt_ok ? "true" : "false");
    std::printf(",\"rows\":[");
    for (std::size_t i = 0; i < g_rows.size(); ++i) {
        const Row& r = g_rows[i];
        std::printf("%s{\"test\":\"%s\",\"sched\":\"%s\",\"skipped\":%s,\"n\":%zu", i ? "," : "",
                    json_escape(r.test).c_str(), json_escape(r.sched).c_str(),
                    r.skipped ? "true" : "false", r.st.count);
        if (r.st.count > 0) {
            std::printf(",\"min_us\":%.3f,\"avg_us\":%.3f,\"p50_us\":%.3f,\"p99_us\":%.3f,"
                        "\"p999_us\":%.3f,\"max_us\":%.3f",
                        r.st.min_us, r.st.avg_us, r.st.p50_us, r.st.p99_us, r.st.p999_us, r.st.max_us);
        }
        if (r.missed >= 0) std::printf(",\"missed\":%ld", r.missed);
        std::printf(",\"note\":\"%s\"}", json_escape(r.note).c_str());
    }
    std::printf("]}\n");
}

void usage(const char* argv0) {
    std::fprintf(stderr,
                 "usage: %s [--samples N] [--slow-samples N] [--period-us US] [--rt-prio P]\n"
                 "          [--sender-prio P] [--load-threads N] [--load-prio P] [--dev-samples N]\n"
                 "          [--skip-slow] [--skip-load] [--starlink PATH] [--vehicle PATH] [--json]\n"
                 "  --samples       samples per fast test (default 2000)\n"
                 "  --slow-samples  samples at the real 250 ms period (default 40 = ~10 s)\n"
                 "  --period-us     fast timer period (default 1000)\n"
                 "  --rt-prio       outage_monitor band (default 18)\n"
                 "  --sender-prio   starlink_rm poller band (default 19)\n"
                 "  --load-threads  busy SCHED_OTHER threads for the load test (default = CPUs)\n"
                 "  --load-prio     their priority (default 10)\n"
                 "  --dev-samples   reads per /dev document (default 500)\n"
                 "  --skip-slow     skip the 250 ms test\n"
                 "  --skip-load     skip the background-load tests\n"
                 "  --json          print one JSON object instead of the table\n",
                 argv0);
}

bool parse_args(int argc, char** argv) {
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        auto num = [&](long lo, long hi, long& out) -> bool {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "%s: %s needs a value\n", argv[0], a.c_str());
                return false;
            }
            const char* v = argv[++i];
            char* end = nullptr;
            const long x = std::strtol(v, &end, 10);
            if (end == v || *end != '\0' || x < lo || x > hi) {
                std::fprintf(stderr, "%s: %s must be %ld..%ld\n", argv[0], a.c_str(), lo, hi);
                return false;
            }
            out = x;
            return true;
        };
        long x = 0;
        if (a == "--samples") {
            if (!num(10, 10000000, x)) return false;
            g_opt.samples = static_cast<std::size_t>(x);
        } else if (a == "--slow-samples") {
            if (!num(2, 100000, x)) return false;
            g_opt.slow_samples = static_cast<std::size_t>(x);
        } else if (a == "--period-us") {
            if (!num(100, 1000000, x)) return false;
            g_opt.period_us = x;
        } else if (a == "--rt-prio") {
            if (!num(1, 255, x)) return false;
            g_opt.rt_prio = static_cast<int>(x);
        } else if (a == "--sender-prio") {
            if (!num(1, 255, x)) return false;
            g_opt.sender_prio = static_cast<int>(x);
        } else if (a == "--load-threads") {
            if (!num(0, 256, x)) return false;
            g_opt.load_threads = static_cast<int>(x);
        } else if (a == "--load-prio") {
            if (!num(1, 255, x)) return false;
            g_opt.load_prio = static_cast<int>(x);
        } else if (a == "--dev-samples") {
            if (!num(1, 1000000, x)) return false;
            g_opt.dev_samples = static_cast<std::size_t>(x);
        } else if (a == "--skip-slow") {
            g_opt.skip_slow = true;
        } else if (a == "--skip-load") {
            g_opt.skip_load = true;
        } else if (a == "--json") {
            g_opt.json = true;
        } else if (a == "--starlink" || a == "--vehicle") {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "%s: %s needs a value\n", argv[0], a.c_str());
                return false;
            }
            (a == "--starlink" ? g_opt.starlink_path : g_opt.vehicle_path) = argv[++i];
        } else if (a == "-h" || a == "--help") {
            usage(argv[0]);
            std::exit(EXIT_SUCCESS);
        } else {
            std::fprintf(stderr, "%s: unknown argument %s\n", argv[0], a.c_str());
            return false;
        }
    }
    return true;
}

void progress(const char* what) {
    if (!g_opt.json) {
        std::fprintf(stderr, "rt_path_bench: %s ...\n", what);
    }
}

}  // namespace

int main(int argc, char** argv) {
    signal(SIGPIPE, SIG_IGN);
    if (!parse_args(argc, argv)) {
        usage(argv[0]);
        return EXIT_FAILURE;
    }
    pthread_setname_np(pthread_self(), "bench_main");

    const std::uint64_t cps = tmg::cycles_per_sec();
    long tick_ns = 0;
    struct _clockperiod cp;
    std::memset(&cp, 0, sizeof(cp));
    if (ClockPeriod(CLOCK_REALTIME, nullptr, &cp, 0) != -1) tick_ns = static_cast<long>(cp.nsec);
    long ncpu = sysconf(_SC_NPROCESSORS_ONLN);
    if (ncpu < 1) ncpu = 1;
    const int load_n = g_opt.load_threads > 0 ? g_opt.load_threads : static_cast<int>(ncpu);

    // MsgSend server: created now, while main is still at the default
    // priority, so it starts at 10 and only runs higher by inheritance.
    ServerArgs server;
    server.chid = ChannelCreate(0);  // no _NTO_CHF_FIXED_PRIORITY
    pthread_t server_th{};
    const bool server_ok = server.chid != -1 &&
                     rt::create_thread(&server_th, "bench_server", rtt_server, &server, SCHED_OTHER, 0,
                                       false, "rt_path_bench") == EOK;

    // ---- real-time band tests at SCHED_FIFO --rt-prio
    const std::string rt_refused = become(SCHED_FIFO, g_opt.rt_prio);
    const bool rt_ok = rt_refused.empty();
    if (!rt_ok) std::fprintf(stderr, "rt_path_bench: %s; measuring at the default priority\n",
                             rt_refused.c_str());
    const int my_prio = rt::self_sched().priority;

    if (!g_opt.skip_slow) {
        progress("timer pulse, 250 ms period (about 10 s)");
        g_rows.push_back(timer_pulse_test("timer pulse 250 ms  (outage_monitor loop)", kSlowPeriodUs,
                                          g_opt.slow_samples, my_prio));
    }
    progress("timer pulse, fast period");
    g_rows.push_back(timer_pulse_test("timer pulse " + std::to_string(g_opt.period_us) + " us  idle",
                                      g_opt.period_us, g_opt.samples, my_prio));
    progress("pulse hand-off poller -> monitor");
    g_rows.push_back(pulse_handoff_test(g_opt.samples));
    if (server_ok) {
        progress("MsgSend/MsgReply round trip");
        bool stopped = false;
        g_rows.push_back(msgsend_test(server.chid, server, g_opt.samples, stopped));
        if (stopped) {
            pthread_join(server_th, nullptr);
            ChannelDestroy(server.chid);
        } else {
            pthread_detach(server_th);
        }
    } else {
        Row r;
        r.test = "MsgSend/Reply round trip";
        r.skipped = true;
        r.note = "server thread/channel setup failed";
        g_rows.push_back(r);
    }
    if (server.chid != -1 && !server_ok) ChannelDestroy(server.chid);  // else destroyed above / still in use
    progress("/dev/starlink and /dev/vehicle reads");
    g_rows.push_back(device_read_test(g_opt.starlink_path, g_opt.dev_samples));
    g_rows.push_back(device_read_test(g_opt.vehicle_path, g_opt.dev_samples));

    // ---- isolation under background load
    if (!g_opt.skip_load) {
        const std::string load_tag = " + " + std::to_string(load_n) + " busy";
        // Baseline: measuring thread is an ordinary SCHED_OTHER thread.
        const std::string base_refused = become(SCHED_OTHER, g_opt.load_prio);
        std::vector<pthread_t> busy = start_load(load_n);
        progress("baseline under load (SCHED_OTHER)");
        Row base = timer_pulse_test("timer " + std::to_string(g_opt.period_us) + " us  OTHER" + load_tag,
                                    g_opt.period_us, g_opt.samples, rt::self_sched().priority);
        if (!base_refused.empty()) base.note = base_refused;
        base.note += (base.note.empty() ? "" : "; ") + std::to_string(busy.size()) +
                     " SCHED_OTHER busy threads at prio " + std::to_string(g_opt.load_prio);
        g_rows.push_back(base);
        stop_load(busy);

        // StarPulse band: same load, measuring thread at SCHED_FIFO --rt-prio.
        busy = start_load(load_n);
        const std::string fifo_refused = become(SCHED_FIFO, g_opt.rt_prio);
        progress("same load at SCHED_FIFO");
        Row fifo = timer_pulse_test("timer " + std::to_string(g_opt.period_us) + " us  FIFO " +
                                        std::to_string(g_opt.rt_prio) + load_tag,
                                    g_opt.period_us, g_opt.samples, rt::self_sched().priority);
        if (!fifo_refused.empty()) fifo.note = fifo_refused;
        fifo.note += (fifo.note.empty() ? "" : "; ") + std::to_string(busy.size()) +
                     " SCHED_OTHER busy threads at prio " + std::to_string(g_opt.load_prio);
        g_rows.push_back(fifo);
        stop_load(busy);
    }

    if (g_opt.json) {
        print_json(cps, tick_ns, static_cast<int>(ncpu), rt_ok);
    } else {
        print_table(cps, tick_ns, static_cast<int>(ncpu), rt_ok);
    }
    return EXIT_SUCCESS;
}
