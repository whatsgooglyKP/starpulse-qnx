#ifndef _QNX_SOURCE
#define _QNX_SOURCE
#endif
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

// outage_monitor — StarPulse real-time QNX outage detector, black-box
// recorder and HTTP telemetry bridge.
//
// Real-time loop (QNX native IPC):
//   name_attach("starpulse_monitor") (or ChannelCreate(0) if that fails) +
//   ConnectAttach(_NTO_SIDE_CHANNEL) + SIGEV_PULSE_INIT + timer_create
//   (CLOCK_MONOTONIC) fire a pulse every 250 ms at SCHED_FIFO priority 18
//   (set with the QNX-native SchedSet()). The loop thread blocks in
//   MsgReceive(), stamps each tick with ClockCycles(), reads /dev/starlink and
//   /dev/vehicle with plain open/read/close (each read is an _IO_READ MsgSend
//   to starlink_rm / vehicle_rm, whose dispatch thread inherits priority 18),
//   and tracks tick-period jitter and loop latency.
//   starlink_rm also sends a kPulseDishSampleReady pulse after every fresh
//   dish sample; the loop records the poller -> monitor hand-off latency
//   (pulse value = sender's ClockCycles) and how old the dish sample is at
//   each tick. Pulses are one-way and never block the sender.
//
// Priority bands (src/common/rt_sched.hpp):
//   18 SCHED_FIFO  loop (main thread)            --prio
//   12 SCHED_FIFO  io_writer: black box + capture --writer-prio (0 = default)
//   10 default     HTTP bridge threads (created before the loop's bump)
//   Disk I/O never runs on the loop: incidents and capture lines go to the
//   io_writer through a bounded queue (256 lines; overflow is counted, never
//   blocks), so a slow fsync can't push a tick past its 250 ms deadline.
//   Shared mutexes are PTHREAD_PRIO_INHERIT.
//
// Incident detection (edge-triggered; each fires once per occurrence):
//   STARLINK_DROP      dish connected true -> false
//   SKY_OBSTRUCTION    obstruction.currently_obstructed == true
//   HIGH_PACKET_LOSS   pop_ping_drop_rate >= 0.25
//   LATENCY_SPIKE      pop_ping_latency_ms >= 150
//   ROAD_SHOCK_GFORCE  Pixel accel_g (or its 1 s peak) >= 1.65 g while moving
// Each incident is one fused JSONL line (dish + vehicle documents verbatim,
// QNX monotonic time, ClockCycles tick stamps) appended + fsync'd to the
// black box (/tmp/starpulse_blackbox.jsonl), kept in memory (latest 50) and
// logged to slogger2 on QNX.
//
// HTTP/1.1 bridge (CORS, application/json) on 0.0.0.0:9202:
//   GET /starlink  latest /dev/starlink JSON (+ top-level copies of the
//                  nested obstruction fields the Pixel app reads)
//   GET /vehicle   latest /dev/vehicle JSON
//   GET /events    JSON array of real black-box incidents (latest 50)
//   POST /reports Drive Report summary from the Android app (one JSON line, <= 64 KiB,
//                  validated; bounded list + JSON-lines file, see --reports)
//   GET /reports  stored Drive Report summaries (JSON array, newest last)
//   GET /metrics   tick_count, p50_us/p95_us/max_us jitter, link states,
//                  gps_dish_skew (GPS fix vs dish sample gap on the same tick), ...
//   GET /health    {"ok":true,"service":"starpulse_outage_monitor"}
//   GET /, /index.html   embedded StarPulse Mission Control HUD (text/html),
//                  polls the endpoints above from the browser
//   GET /capture   real drive-capture JSONL (/tmp/starpulse_drive_capture.jsonl),
//                  one line per 4 Hz tick, written only while /dev/starlink or
//                  /dev/vehicle reports live data (404 until the first live tick)
//                  optional ?from_ms=&to_ms= keeps only lines in that time window, and
//                  an optional "Range: bytes=-N" keeps only the END of the answer
//                  (whole lines), for the Android Drive Report's session window
//
// Usage:
//   outage_monitor [--http-port 9202] [--log <path>] [--period-ms 250]
//                  [--prio 18] [--starlink <path>] [--vehicle <path>]
//                  [--shock-g 1.65] [--shock-min-mph 3] [--ticks <n>]
//                  [--capture <path>] [--no-capture] [--writer-prio 12]

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cerrno>
#include <cmath>
#include <cstdarg>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <string>
#include <utility>
#include <vector>

#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>
#include <sys/dispatch.h>
#include <sys/iomsg.h>
#include <sys/neutrino.h>
#include <sys/siginfo.h>
#include <sys/syspage.h>

#if defined(__QNX__) && !defined(STARPULSE_NO_SLOG2)
#include <sys/slog2.h>
#define STARPULSE_HAVE_SLOG2 1
#endif

#include "dashboard_html.hpp"
#include "ipc_protocol.hpp"
#include "mini_json.hpp"
#include "qnx_timing.hpp"
#include "capture_select.hpp"
#include "rt_sched.hpp"

namespace {

namespace js = starpulse::json;
namespace tmg = starpulse::timing;
namespace rt = starpulse::rt;

struct Config {
    std::uint16_t http_port = 9202;
    std::string log_path = "/tmp/starpulse_blackbox.jsonl";
    long period_ms = 250;
    int prio = rt::kPrioMonitorLoop;
    int writer_prio = rt::kPrioIoWriter;
    std::string starlink_path = "/dev/starlink";
    std::string vehicle_path = "/dev/vehicle";
    double shock_g = 1.65;
    double shock_min_mph = 3.0;
    double drop_rate_threshold = 0.25;
    double latency_threshold_ms = 150.0;
    unsigned long ticks = 0;  // 0 = run forever
    std::string capture_path = "/tmp/starpulse_drive_capture.jsonl";
    bool capture_enabled = true;
    std::string reports_path = "/tmp/starpulse_drive_reports.jsonl";
};

Config g_cfg;

constexpr std::size_t kMaxEvents = 50;
constexpr std::size_t kMaxReports = 50;                 // newest Drive Reports kept
constexpr std::size_t kMaxReportBytes = 64 * 1024;      // per POST /reports body
constexpr std::size_t kReportsFileCompactBytes = 4ULL * 1024 * 1024;
constexpr std::size_t kStatsWindow = 4096;
constexpr std::size_t kMaxDeviceBytes = 64 * 1024;
// Kernel-timeout budget for ONE device read() (a MsgSendv to starlink_rm / vehicle_rm).
// 50 ms is a fifth of the 250 ms tick: a resource manager that accepts the request and
// then stalls costs at most this much of one tick instead of blocking the loop forever.
// Healthy reads take microseconds, so the budget never fires in normal operation.
constexpr std::uint64_t kDeviceReadTimeoutNs = 50ULL * 1000ULL * 1000ULL;
constexpr std::uint64_t kCaptureMaxBytes = 32ULL * 1024 * 1024;  // rotate to <path>.prev

// ------------------------------------------------------------------ logging

#ifdef STARPULSE_HAVE_SLOG2
slog2_buffer_t g_slog = nullptr;
bool g_slog_ok = false;

void slog_init() {
    slog2_buffer_set_config_t cfg;
    std::memset(&cfg, 0, sizeof(cfg));
    cfg.num_buffers = 1;
    cfg.buffer_set_name = "starpulse_outage_monitor";
    cfg.verbosity_level = SLOG2_INFO;
    cfg.buffer_config[0].buffer_name = "incidents";
    cfg.buffer_config[0].num_pages = 8;
    if (slog2_register(&cfg, &g_slog, 0) == 0) {
        g_slog_ok = true;
    } else {
        std::fprintf(stderr, "outage_monitor: slog2_register failed (%s); stderr only\n",
                     std::strerror(errno));
    }
}
#else
void slog_init() {}
#endif

void sp_log(bool warning, const char* fmt, ...) __attribute__((format(printf, 2, 3)));
void sp_log(bool warning, const char* fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    std::vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
#ifdef STARPULSE_HAVE_SLOG2
    if (g_slog_ok) {
        slog2c(g_slog, 0, warning ? SLOG2_WARNING : SLOG2_INFO, buf);
    }
#else
    (void)warning;
#endif
    std::fprintf(stderr, "outage_monitor: %s\n", buf);
}

// ------------------------------------------------------------------ shared state

struct Shared {
    std::string starlink_doc;
    std::string vehicle_doc;
    std::deque<std::string> events;  // latest kMaxEvents JSON lines
    std::uint64_t event_count = 0;
    std::uint64_t blackbox_write_errors = 0;
    std::uint64_t device_read_timeouts = 0;  // device reads cut off by the kernel timeout
    bool mlockall_ok = false;                // mlockall(MCL_CURRENT | MCL_FUTURE) returned 0
    std::uint64_t tick_count = 0;
    std::uint64_t pulses_missed = 0;
    bool starlink_connected = false;
    bool vehicle_connected = false;
    std::vector<double> jitter_us;   // ring of |interval - period|
    std::vector<double> loop_us;     // ring of pulse-to-done latency
    std::size_t jitter_next = 0;
    std::size_t loop_next = 0;
    int sched_policy = -1;
    int sched_prio = -1;
    int chid = -1;
    std::uint64_t capture_bytes = 0;   // bytes committed to the current capture file
    std::uint64_t capture_lines = 0;   // live ticks recorded since start
    std::uint64_t capture_errors = 0;
    std::deque<std::pair<std::string, std::string>> reports;  // (id, one-line JSON), oldest first
    std::uint64_t reports_file_bytes = 0;
    std::uint64_t reports_write_errors = 0;
    std::uint64_t reports_rejected = 0;
    // GPS-to-dish sample skew on the same tick, in microseconds (|a - b|).
    std::vector<double> gps_skew_us;      // vehicle fix_utc_ms vs starlink polled_at_unix_ms
    std::vector<double> rx_skew_us;       // vehicle received_at_unix_ms vs polled_at_unix_ms (QNX clock)
    std::size_t gps_skew_next = 0;
    std::size_t rx_skew_next = 0;
    double gps_skew_last_ms = 0.0;
    bool gps_skew_has_last = false;
    // Real-time bookkeeping.
    rt::SchedInfo loop_sched;
    rt::SchedInfo writer_sched;
    rt::SchedInfo http_sched;
    bool name_attached = false;
    std::uint64_t data_ready_pulses = 0;
    std::uint64_t last_data_ready_mono = 0;
    std::vector<double> handoff_us;      // starlink_rm publish -> monitor receive (pulse)
    std::vector<double> sample_age_us;   // age of the newest dish sample at each tick
    std::size_t handoff_next = 0;
    std::size_t sample_age_next = 0;
    std::uint64_t write_queue_peak = 0;
    std::uint64_t write_queue_dropped = 0;
};

// Re-initialised in main() as explicit PTHREAD_PRIO_INHERIT mutexes (the loop
// at 18 shares g_mutex with HTTP threads at 10 and the io_writer at 12).
pthread_mutex_t g_mutex = PTHREAD_MUTEX_INITIALIZER;
Shared g_shared;
std::uint64_t g_start_mono_ns = 0;

void ring_push(std::vector<double>& ring, std::size_t& next, double v) {
    if (ring.size() < kStatsWindow) {
        ring.push_back(v);
    } else {
        ring[next] = v;
    }
    next = (next + 1) % kStatsWindow;
}

std::uint64_t mono_ns() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<std::uint64_t>(ts.tv_sec) * 1000000000ULL +
           static_cast<std::uint64_t>(ts.tv_nsec);
}

std::int64_t unix_ms() {
    timespec ts{};
    clock_gettime(CLOCK_REALTIME, &ts);
    return static_cast<std::int64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

// ------------------------------------------------------------------ device reads

// Arm a one-shot kernel timeout on this thread's NEXT MsgSend*() (read() and close()
// on a resource-manager fd each end in one). TimerTimeout() applies only to the very
// next kernel call, so call this immediately before read()/close(), with nothing in
// between. If arming fails we just proceed without a timeout (the old behaviour).
void arm_device_timeout() {
    struct sigevent ev;
    std::memset(&ev, 0, sizeof(ev));
    SIGEV_UNBLOCK_INIT(&ev);
    std::uint64_t timeout_ns = kDeviceReadTimeoutNs;
    (void)TimerTimeout(CLOCK_MONOTONIC, _NTO_TIMEOUT_SEND | _NTO_TIMEOUT_REPLY, &ev,
                       &timeout_ns, nullptr);
}

// Read a whole resource-manager document: open -> read* -> close. On QNX
// each call is a message to the owning resource manager. Each read() is bounded by
// kDeviceReadTimeoutNs (open() is not: it is several kernel calls).
bool read_device(const std::string& path, std::string& out, std::string& err) {
    out.clear();
    const int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        err = std::strerror(errno);
        return false;
    }
    char buf[4096];
    for (;;) {
        arm_device_timeout();  // must stay the last thing before read()
        const ssize_t n = read(fd, buf, sizeof(buf));
        if (n < 0) {
            const int rerr = errno;
            if (rerr == EINTR) continue;
            if (rerr == ETIMEDOUT) {
                // Hung resource manager: report the device unavailable for this tick.
                err = "read timed out (50 ms budget)";
                pthread_mutex_lock(&g_mutex);
                ++g_shared.device_read_timeouts;
                pthread_mutex_unlock(&g_mutex);
                arm_device_timeout();  // close() is a message to the same stalled server
            } else {
                err = std::strerror(rerr);
            }
            close(fd);
            return false;
        }
        if (n == 0) break;
        out.append(buf, static_cast<std::size_t>(n));
        if (out.size() > kMaxDeviceBytes) {
            err = "document too large";
            close(fd);
            return false;
        }
    }
    close(fd);
    while (!out.empty() && (out.back() == '\n' || out.back() == '\r' || out.back() == ' ')) {
        out.pop_back();
    }
    if (out.empty()) {
        err = "empty read";
        return false;
    }
    return true;
}

std::string unavailable_doc(const char* status, const std::string& path, const std::string& err) {
    std::string o = "{\"connected\":false,\"status\":";
    js::append_escaped(o, status);
    o += ",\"path\":";
    js::append_escaped(o, path);
    o += ",\"error\":";
    js::append_escaped(o, err);
    o += "}";
    return o;
}

// The Pixel app reads obstruction fields at the top level; starlink_rm nests
// them under "obstruction". Add verbatim top-level copies (never new values).
std::string flatten_starlink(const std::string& doc, const js::Value& root) {
    const js::Value* ob = root.get("obstruction");
    if (ob == nullptr || !ob->is_object() || doc.empty() || doc.back() != '}') {
        return doc;
    }
    static const char* const kKeys[] = {"currently_obstructed", "fraction_obstructed", "valid_s",
                                        "time_obstructed", "wedge_fraction_obstructed",
                                        "wedge_abs_fraction_obstructed"};
    std::string extra;
    for (const char* k : kKeys) {
        const js::Value* v = ob->get(k);
        if (v == nullptr || root.get(k) != nullptr) continue;
        extra += ",\"";
        extra += k;
        extra += "\":";
        extra += js::raw(doc, *v);
    }
    const js::Value* gps = root.path("gps.gps_sats");
    if (gps != nullptr && root.get("gps_sats") == nullptr) {
        extra += ",\"gps_sats\":" + js::raw(doc, *gps);
    }
    if (extra.empty()) return doc;
    std::string out = doc.substr(0, doc.size() - 1);
    if (root.obj.empty()) extra.erase(0, 1);
    out += extra;
    out += "}";
    return out;
}

// ------------------------------------------------------------------ detection

struct DishView {
    bool readable = false;   // device read + JSON parsed
    bool connected = false;
    bool has_latency = false;
    double latency_ms = 0.0;
    bool has_drop = false;
    double drop_rate = 0.0;
    bool obstructed = false;
    bool has_fraction = false;
    double fraction = 0.0;
};

struct VehicleView {
    bool readable = false;
    bool connected = false;
    bool has_g = false;
    double g = 0.0;          // max(accel_g, g_peak_1s)
    bool has_speed = false;
    double speed_mph = 0.0;
};

DishView view_dish(const js::Value& r) {
    DishView d;
    d.readable = true;
    js::get_bool(r.get("connected"), d.connected);
    d.has_latency = js::get_number(r.get("pop_ping_latency_ms"), d.latency_ms);
    d.has_drop = js::get_number(r.get("pop_ping_drop_rate"), d.drop_rate);
    if (!js::get_bool(r.path("obstruction.currently_obstructed"), d.obstructed)) {
        js::get_bool(r.get("currently_obstructed"), d.obstructed);
    }
    d.has_fraction = js::get_number(r.path("obstruction.fraction_obstructed"), d.fraction) ||
                     js::get_number(r.get("fraction_obstructed"), d.fraction);
    return d;
}

VehicleView view_vehicle(const js::Value& r) {
    VehicleView v;
    v.readable = true;
    js::get_bool(r.get("connected"), v.connected);
    double a = 0.0, peak = 0.0;
    const bool ha = js::get_number(r.get("accel_g"), a);
    const bool hp = js::get_number(r.get("g_peak_1s"), peak);
    v.has_g = ha || hp;
    v.g = ha && hp ? std::max(a, peak) : (ha ? a : peak);
    v.has_speed = js::get_number(r.get("speed_mph"), v.speed_mph);
    return v;
}

struct TickInfo {
    std::uint64_t tick = 0;
    std::uint64_t cycles = 0;
    std::uint64_t mono = 0;
    std::int64_t unix_ms = 0;
    double interval_us = -1.0;
    double jitter_us = -1.0;
    double read_us = 0.0;
};

int g_blackbox_fd = -1;

// ------------------------------------------------------------------ io_writer
// The real-time loop never touches the disk. It hands finished lines to the
// io_writer thread (SCHED_FIFO --writer-prio, default 12) through a bounded
// queue; if the queue is full the line is dropped and counted rather than
// letting a slow write or fsync delay the next 250 ms tick.

enum class WriteKind { kBlackbox, kCapture };

struct WriteJob {
    WriteKind kind;
    std::string line;
    std::uint64_t seq;
};

constexpr std::size_t kWriteQueueMax = 256;
pthread_mutex_t g_wq_mutex = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t g_wq_cond = PTHREAD_COND_INITIALIZER;
std::deque<WriteJob> g_wq;
bool g_wq_stop = false;

void enqueue_write(WriteKind kind, std::string line, std::uint64_t seq) {
    bool queued = false;
    std::size_t depth = 0;
    pthread_mutex_lock(&g_wq_mutex);
    if (g_wq.size() < kWriteQueueMax) {
        g_wq.push_back(WriteJob{kind, std::move(line), seq});
        depth = g_wq.size();
        queued = true;
        pthread_cond_signal(&g_wq_cond);
    }
    pthread_mutex_unlock(&g_wq_mutex);
    pthread_mutex_lock(&g_mutex);
    if (queued) {
        if (depth > g_shared.write_queue_peak) g_shared.write_queue_peak = depth;
    } else {
        ++g_shared.write_queue_dropped;
        if (kind == WriteKind::kBlackbox) {
            ++g_shared.blackbox_write_errors;
        } else {
            ++g_shared.capture_errors;
        }
    }
    pthread_mutex_unlock(&g_mutex);
}

std::size_t write_queue_depth() {
    pthread_mutex_lock(&g_wq_mutex);
    const std::size_t n = g_wq.size();
    pthread_mutex_unlock(&g_wq_mutex);
    return n;
}

// io_writer thread: append + fsync one incident line.
void blackbox_write(const WriteJob& j) {
    bool wrote = false;
    if (g_blackbox_fd >= 0) {
        const std::string l = j.line + "\n";
        std::size_t off = 0;
        while (off < l.size()) {
            const ssize_t w = write(g_blackbox_fd, l.data() + off, l.size() - off);
            if (w < 0 && errno == EINTR) continue;
            if (w <= 0) break;
            off += static_cast<std::size_t>(w);
        }
        wrote = off == l.size() && fsync(g_blackbox_fd) == 0;
    }
    if (!wrote) {
        pthread_mutex_lock(&g_mutex);
        ++g_shared.blackbox_write_errors;
        pthread_mutex_unlock(&g_mutex);
        sp_log(true, "black-box write FAILED for incident #%llu",
               static_cast<unsigned long long>(j.seq));
    }
}

void capture_write(const std::string& line);  // drive capture section below

void* writer_main(void*) {
    const rt::SchedInfo me = rt::self_sched();
    pthread_mutex_lock(&g_mutex);
    g_shared.writer_sched = me;
    pthread_mutex_unlock(&g_mutex);
    std::fprintf(stderr, "outage_monitor: io_writer thread %s\n", rt::describe(me).c_str());
    for (;;) {
        pthread_mutex_lock(&g_wq_mutex);
        while (g_wq.empty() && !g_wq_stop) {
            pthread_cond_wait(&g_wq_cond, &g_wq_mutex);
        }
        if (g_wq.empty() && g_wq_stop) {
            pthread_mutex_unlock(&g_wq_mutex);
            break;
        }
        std::deque<WriteJob> batch;
        batch.swap(g_wq);
        pthread_mutex_unlock(&g_wq_mutex);
        for (const WriteJob& j : batch) {
            if (j.kind == WriteKind::kBlackbox) {
                blackbox_write(j);
            } else {
                capture_write(j.line);
            }
        }
    }
    return nullptr;
}

void writer_stop(pthread_t th) {
    pthread_mutex_lock(&g_wq_mutex);
    g_wq_stop = true;
    pthread_cond_signal(&g_wq_cond);
    pthread_mutex_unlock(&g_wq_mutex);
    pthread_join(th, nullptr);
}

void record_incident(const char* type, const std::string& detail_json, const TickInfo& t,
                     const std::string& dish_doc, bool dish_ok, const std::string& veh_doc,
                     bool veh_ok) {
    std::string line;
    line.reserve(dish_doc.size() + veh_doc.size() + 512);
    pthread_mutex_lock(&g_mutex);
    const std::uint64_t seq = ++g_shared.event_count;
    pthread_mutex_unlock(&g_mutex);

    line += "{\"event\":\"";
    line += type;
    line += "\",\"event_seq\":" + js::num_u64(seq);
    line += ",\"detail\":" + detail_json;
    line += ",\"unix_ms\":" + js::num_i64(t.unix_ms);
    line += ",\"qnx_mono_ns\":" + js::num_u64(t.mono);
    line += ",\"tick\":" + js::num_u64(t.tick);
    line += ",\"tick_clock_cycles\":" + js::num_u64(t.cycles);
    line += ",\"cycles_per_sec\":" + js::num_u64(tmg::cycles_per_sec());
    line += ",\"tick_interval_us\":" + (t.interval_us < 0 ? std::string("null") : js::num(t.interval_us));
    line += ",\"tick_jitter_us\":" + (t.jitter_us < 0 ? std::string("null") : js::num(t.jitter_us));
    line += ",\"device_read_us\":" + js::num(t.read_us);
    line += ",\"starlink\":" + (dish_ok ? dish_doc : std::string("null"));
    line += ",\"vehicle\":" + (veh_ok ? veh_doc : std::string("null"));
    line += "}";

    pthread_mutex_lock(&g_mutex);
    g_shared.events.push_back(line);
    while (g_shared.events.size() > kMaxEvents) g_shared.events.pop_front();
    pthread_mutex_unlock(&g_mutex);

    // Append + fsync happen on the io_writer thread, off the real-time loop.
    enqueue_write(WriteKind::kBlackbox, std::move(line), seq);

    sp_log(true, "INCIDENT #%llu %s %s tick=%llu", static_cast<unsigned long long>(seq), type,
         detail_json.c_str(), static_cast<unsigned long long>(t.tick));
}

std::string detail_num(const char* field, double value, double threshold) {
    return std::string("{\"field\":\"") + field + "\",\"value\":" + js::num(value) +
           ",\"threshold\":" + js::num(threshold) + "}";
}

struct EdgeState {
    bool dish_known = false;
    bool dish_was_connected = false;
    bool obstructed_active = false;
    bool loss_active = false;
    bool latency_active = false;
    bool shock_active = false;
};

EdgeState g_edges;

void detect(const TickInfo& t, const DishView& d, const VehicleView& v, const std::string& dish_doc,
            const std::string& veh_doc) {
    // STARLINK_DROP: true -> false transition (including starlink_rm vanishing).
    const bool dish_connected = d.readable && d.connected;
    if (g_edges.dish_known && g_edges.dish_was_connected && !dish_connected) {
        record_incident("STARLINK_DROP",
                        std::string("{\"field\":\"connected\",\"from\":true,\"to\":false,\"reason\":") +
                            (d.readable ? "\"dish_reported_disconnected\"" : "\"starlink_rm_unreadable\"") + "}",
                        t, dish_doc, d.readable, veh_doc, v.readable);
    }
    if (d.readable || g_edges.dish_known) {
        g_edges.dish_known = true;
        g_edges.dish_was_connected = dish_connected;
    }

    const bool obstructed = dish_connected && d.obstructed;
    if (obstructed && !g_edges.obstructed_active) {
        std::string det = "{\"field\":\"obstruction.currently_obstructed\",\"value\":true";
        if (d.has_fraction) det += ",\"fraction_obstructed\":" + js::num(d.fraction);
        det += "}";
        record_incident("SKY_OBSTRUCTION", det, t, dish_doc, d.readable, veh_doc, v.readable);
    }
    g_edges.obstructed_active = obstructed;

    const bool loss = dish_connected && d.has_drop && d.drop_rate >= g_cfg.drop_rate_threshold;
    if (loss && !g_edges.loss_active) {
        record_incident("HIGH_PACKET_LOSS",
                        detail_num("pop_ping_drop_rate", d.drop_rate, g_cfg.drop_rate_threshold), t,
                        dish_doc, d.readable, veh_doc, v.readable);
    }
    g_edges.loss_active = loss;

    const bool spike = dish_connected && d.has_latency && d.latency_ms >= g_cfg.latency_threshold_ms;
    if (spike && !g_edges.latency_active) {
        record_incident("LATENCY_SPIKE",
                        detail_num("pop_ping_latency_ms", d.latency_ms, g_cfg.latency_threshold_ms),
                        t, dish_doc, d.readable, veh_doc, v.readable);
    }
    g_edges.latency_active = spike;

    const bool moving = g_cfg.shock_min_mph <= 0.0 ||
                        (v.has_speed && v.speed_mph >= g_cfg.shock_min_mph);
    const bool shock = v.readable && v.connected && v.has_g && v.g >= g_cfg.shock_g && moving;
    if (shock && !g_edges.shock_active) {
        std::string det = detail_num("accel_g", v.g, g_cfg.shock_g);
        det.pop_back();
        det += ",\"speed_mph\":" + (v.has_speed ? js::num(v.speed_mph) : std::string("null")) + "}";
        record_incident("ROAD_SHOCK_GFORCE", det, t, dish_doc, d.readable, veh_doc, v.readable);
    }
    g_edges.shock_active = shock;
}

// ------------------------------------------------------------------ drive capture

// Written by the io_writer (rotation); read by the loop and HTTP threads.
std::atomic<int> g_capture_fd{-1};
// Guards the capture file + g_capture_committed between the io_writer and
// GET /capture. The loop never takes it, so disk I/O can't block a tick.
pthread_mutex_t g_capture_mutex = PTHREAD_MUTEX_INITIALIZER;
std::uint64_t g_capture_committed = 0;  // bytes of whole lines in the current file
std::uint64_t g_capture_written_lines = 0;

void capture_open() {
    if (!g_cfg.capture_enabled) return;
    g_capture_fd = open(g_cfg.capture_path.c_str(), O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (g_capture_fd < 0) {
        std::fprintf(stderr, "outage_monitor: cannot open drive capture %s: %s\n",
                     g_cfg.capture_path.c_str(), std::strerror(errno));
        return;
    }
    struct stat st;
    std::memset(&st, 0, sizeof(st));
    if (fstat(g_capture_fd, &st) == 0 && st.st_size > 0) {
        g_capture_committed = static_cast<std::uint64_t>(st.st_size);
        pthread_mutex_lock(&g_mutex);
        g_shared.capture_bytes = static_cast<std::uint64_t>(st.st_size);
        pthread_mutex_unlock(&g_mutex);
    }
}

// One JSONL line per tick, ONLY when /dev/starlink or /dev/vehicle currently
// reports connected:true. The documents are the real device reads, verbatim;
// an offline source is recorded as null. Nothing is written while both are
// offline, so the file never contains placeholder data.
void capture_tick(const TickInfo& t, bool dish_live, const std::string& dish_doc, bool veh_live,
                  const std::string& veh_doc) {
    if (g_capture_fd < 0 || (!dish_live && !veh_live)) return;
    if ((dish_live && dish_doc.find('\n') != std::string::npos) ||
        (veh_live && veh_doc.find('\n') != std::string::npos)) {
        return;  // never break the one-line-per-tick framing
    }
    std::string line;
    line.reserve(dish_doc.size() + veh_doc.size() + 160);
    line += "{\"capture\":\"starpulse_drive\",\"unix_ms\":" + js::num_i64(t.unix_ms);
    line += ",\"qnx_mono_ns\":" + js::num_u64(t.mono);
    line += ",\"tick\":" + js::num_u64(t.tick);
    line += ",\"starlink\":" + (dish_live ? dish_doc : std::string("null"));
    line += ",\"vehicle\":" + (veh_live ? veh_doc : std::string("null"));
    line += "}\n";
    enqueue_write(WriteKind::kCapture, std::move(line), t.tick);
}

// io_writer thread: append one capture line, rotate at kCaptureMaxBytes.
void capture_write(const std::string& line) {
    std::uint64_t ok_lines = 0, errors = 0;
    pthread_mutex_lock(&g_capture_mutex);
    const int fd = g_capture_fd;
    if (fd < 0) {
        pthread_mutex_unlock(&g_capture_mutex);
        return;
    }
    std::size_t off = 0;
    while (off < line.size()) {
        const ssize_t w = write(fd, line.data() + off, line.size() - off);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) break;
        off += static_cast<std::size_t>(w);
    }
    if (off == line.size()) {
        g_capture_committed += off;
        ++g_capture_written_lines;
        ok_lines = 1;
    } else {
        ++errors;
        // Drop a partial line so the file stays valid JSONL.
        if (off > 0 && ftruncate(fd, static_cast<off_t>(g_capture_committed)) != 0) {
            ++errors;
        }
    }
    if (g_capture_committed >= kCaptureMaxBytes) {
        close(fd);
        const std::string prev = g_cfg.capture_path + ".prev";
        if (rename(g_cfg.capture_path.c_str(), prev.c_str()) != 0) {
            unlink(g_cfg.capture_path.c_str());
        }
        g_capture_fd = open(g_cfg.capture_path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_APPEND, 0644);
        g_capture_committed = 0;
    } else if (ok_lines != 0 && g_capture_written_lines % 8 == 0) {
        fsync(fd);
    }
    const std::uint64_t committed = g_capture_committed;
    pthread_mutex_unlock(&g_capture_mutex);

    pthread_mutex_lock(&g_mutex);
    g_shared.capture_bytes = committed;
    g_shared.capture_lines += ok_lines;
    g_shared.capture_errors += errors;
    pthread_mutex_unlock(&g_mutex);
}


// ------------------------------------------------------------------ Drive Reports

// A Drive Report summary is posted by the Android app when the user taps
// Generate Report. It is validated, stored in a bounded in-memory list, and
// appended to a JSON-lines file. Nothing is ever created by outage_monitor itself.

bool geo_pair_ok(const js::Value& v) {
    if (!v.is_array() || v.arr.size() != 2 || !v.arr[0].is_number() || !v.arr[1].is_number()) return false;
    const double lat = v.arr[0].num, lon = v.arr[1].num;
    return lat >= -90.0 && lat <= 90.0 && lon >= -180.0 && lon <= 180.0;
}

bool geo_list_ok(const js::Value* v, std::size_t max_n) {
    if (v == nullptr) return true;
    if (!v->is_array() || v->arr.size() > max_n) return false;
    for (const auto& p : v->arr) {
        if (!geo_pair_ok(p)) return false;
    }
    return true;
}

bool str_list_ok(const js::Value* v, std::size_t max_n, std::size_t max_len) {
    if (v == nullptr) return true;
    if (!v->is_array() || v->arr.size() > max_n) return false;
    for (const auto& s : v->arr) {
        if (!s.is_string() || s.str.size() > max_len) return false;
    }
    return true;
}

// Returns "" when valid, otherwise a short machine-readable reason.
std::string validate_report(const std::string& body, std::string& id_out) {
    if (body.empty()) return "empty_body";
    if (body.size() > kMaxReportBytes) return "too_large";
    if (body.find('\n') != std::string::npos || body.find('\r') != std::string::npos) {
        return "must_be_single_line_json";
    }
    js::Value root;
    if (!js::parse(body, root) || !root.is_object()) return "invalid_json";
    const js::Value* id = root.get("id");
    if (id == nullptr || !id->is_string() || id->str.empty() || id->str.size() > 64) return "bad_id";
    for (const char ch : id->str) {
        const auto c = static_cast<unsigned char>(ch);
        if (c < 0x20 || c == '"' || c == '\\') return "bad_id";
    }
    double start_ms = 0.0, stop_ms = 0.0;
    if (!js::get_number(root.get("start_ms"), start_ms) || !js::get_number(root.get("stop_ms"), stop_ms)) {
        return "bad_session_times";
    }
    if (start_ms < 1.0e12 || stop_ms < start_ms) return "bad_session_times";
    const char* const kNum[] = {"distance_mi", "connected_pct", "drop_count", "ping_p50_ms", "ping_p95_ms"};
    for (const char* k : kNum) {
        const js::Value* v = root.get(k);
        if (v != nullptr && !v->is_null() && !v->is_number()) return "bad_number";
    }
    const js::Value* cp = root.get("connected_pct");
    if (cp != nullptr && cp->is_number() && (cp->num < 0.0 || cp->num > 100.0)) return "bad_number";
    if (!geo_list_ok(root.get("route"), 400)) return "bad_route";
    if (!str_list_ok(root.get("findings"), 12, 400)) return "bad_findings";
    if (!str_list_ok(root.get("next_drive"), 12, 600)) return "bad_next_drive";
    const js::Value* worst = root.get("worst");
    if (worst != nullptr && !worst->is_null()) {
        if (!worst->is_object() || !geo_list_ok(worst->get("points"), 80)) return "bad_worst";
    }
    const js::Value* drops = root.get("drops");
    if (drops != nullptr && (!drops->is_array() || drops->arr.size() > 60)) return "bad_drops";
    const js::Value* where = root.get("where_next");
    if (where != nullptr && (!where->is_array() || where->arr.size() > 4)) return "bad_where_next";
    id_out = id->str;
    return "";
}

bool write_all_fd(int fd, const std::string& s) {
    std::size_t off = 0;
    while (off < s.size()) {
        const ssize_t w = write(fd, s.data() + off, s.size() - off);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) return false;
        off += static_cast<std::size_t>(w);
    }
    return true;
}

// Called with g_mutex held. Rewrites the file from memory (atomic rename).
void reports_compact_locked() {
    const std::string tmp = g_cfg.reports_path + ".tmp";
    const int fd = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) {
        ++g_shared.reports_write_errors;
        return;
    }
    std::uint64_t bytes = 0;
    bool ok = true;
    for (const auto& r : g_shared.reports) {
        const std::string l = r.second + "\n";
        ok = ok && write_all_fd(fd, l);
        bytes += l.size();
    }
    ok = ok && fsync(fd) == 0;
    close(fd);
    if (ok && rename(tmp.c_str(), g_cfg.reports_path.c_str()) == 0) {
        g_shared.reports_file_bytes = bytes;
    } else {
        unlink(tmp.c_str());
        ++g_shared.reports_write_errors;
    }
}

// Stores a validated report. Same id replaces the earlier row (re-tapping Generate Report).
bool reports_store(const std::string& id, const std::string& line) {
    pthread_mutex_lock(&g_mutex);
    bool replaced = false;
    for (auto it = g_shared.reports.begin(); it != g_shared.reports.end(); ++it) {
        if (it->first == id) {
            g_shared.reports.erase(it);
            replaced = true;
            break;
        }
    }
    g_shared.reports.emplace_back(id, line);
    while (g_shared.reports.size() > kMaxReports) g_shared.reports.pop_front();
    bool ok = true;
    if (replaced || g_shared.reports_file_bytes + line.size() + 1 > kReportsFileCompactBytes) {
        reports_compact_locked();
        ok = g_shared.reports_write_errors == 0;
    } else {
        const int fd = open(g_cfg.reports_path.c_str(), O_WRONLY | O_CREAT | O_APPEND, 0644);
        if (fd < 0 || !write_all_fd(fd, line + "\n") || fsync(fd) != 0) {
            ++g_shared.reports_write_errors;
            ok = false;
        } else {
            g_shared.reports_file_bytes += line.size() + 1;
        }
        if (fd >= 0) close(fd);
    }
    pthread_mutex_unlock(&g_mutex);
    return ok;
}

// Loads the newest valid lines from the file at start-up; later lines win on equal id.
void reports_load() {
    FILE* f = std::fopen(g_cfg.reports_path.c_str(), "r");
    if (f == nullptr) return;
    std::string line;
    int ch;
    auto take = [&]() {
        std::string id;
        if (!line.empty() && validate_report(line, id).empty()) {
            for (auto it = g_shared.reports.begin(); it != g_shared.reports.end(); ++it) {
                if (it->first == id) {
                    g_shared.reports.erase(it);
                    break;
                }
            }
            g_shared.reports.emplace_back(id, line);
            while (g_shared.reports.size() > kMaxReports) g_shared.reports.pop_front();
        }
        line.clear();
    };
    while ((ch = std::fgetc(f)) != EOF) {
        if (ch == '\n') {
            take();
        } else if (line.size() <= kMaxReportBytes) {
            line.push_back(static_cast<char>(ch));
        }
    }
    take();
    std::fclose(f);
    struct stat st;
    std::memset(&st, 0, sizeof(st));
    if (stat(g_cfg.reports_path.c_str(), &st) == 0) g_shared.reports_file_bytes = static_cast<std::uint64_t>(st.st_size);
}

std::string reports_json() {
    pthread_mutex_lock(&g_mutex);
    std::string o = "[";
    bool first = true;
    for (const auto& r : g_shared.reports) {
        if (!first) o += ",";
        first = false;
        o += r.second;
    }
    o += "]";
    pthread_mutex_unlock(&g_mutex);
    return o;
}

// ------------------------------------------------------------------ HTTP bridge

tmg::Stats stats_of(const std::vector<double>& ring) {
    tmg::StatsCollector c;
    c.reserve(ring.size());
    for (const double x : ring) c.add_us(x);
    return c.compute();
}

std::string skew_json(const tmg::Stats& st, const char* basis, bool has_last, double last_ms) {
    std::string o = "{\"basis\":";
    js::append_escaped(o, basis);
    o += ",\"samples\":" + js::num_u64(st.count);
    if (st.count == 0) {
        o += ",\"p50_ms\":null,\"p95_ms\":null,\"max_ms\":null";
    } else {
        o += ",\"p50_ms\":" + js::num(st.p50_us / 1000.0);
        o += ",\"p95_ms\":" + js::num(st.p95_us / 1000.0);
        o += ",\"max_ms\":" + js::num(st.max_us / 1000.0);
    }
    o += has_last ? ",\"last_signed_ms\":" + js::num(last_ms) : std::string(",\"last_signed_ms\":null");
    o += "}";
    return o;
}

std::string us_stats_json(const tmg::Stats& st) {
    if (st.count == 0) {
        return "{\"samples\":0,\"p50_us\":null,\"p95_us\":null,\"p99_us\":null,\"max_us\":null}";
    }
    return "{\"samples\":" + js::num_u64(st.count) + ",\"p50_us\":" + js::num(st.p50_us) +
           ",\"p95_us\":" + js::num(st.p95_us) + ",\"p99_us\":" + js::num(st.p99_us) +
           ",\"max_us\":" + js::num(st.max_us) + "}";
}

std::string metrics_json() {
    const std::size_t wq_depth = write_queue_depth();
    pthread_mutex_lock(&g_mutex);
    const tmg::Stats j = stats_of(g_shared.jitter_us);
    const tmg::Stats l = stats_of(g_shared.loop_us);
    const Shared& s = g_shared;
    std::string o = "{\"service\":\"starpulse_outage_monitor\"";
    o += ",\"tick_count\":" + js::num_u64(s.tick_count);
    o += ",\"period_ms\":" + std::to_string(g_cfg.period_ms);
    o += ",\"p50_us\":" + js::num(j.p50_us);
    o += ",\"p95_us\":" + js::num(j.p95_us);
    o += ",\"p99_us\":" + js::num(j.p99_us);
    o += ",\"max_us\":" + js::num(j.max_us);
    o += ",\"jitter_samples\":" + js::num_u64(j.count);
    o += ",\"loop_latency\":{\"p50_us\":" + js::num(l.p50_us) + ",\"p95_us\":" + js::num(l.p95_us) +
         ",\"max_us\":" + js::num(l.max_us) + ",\"samples\":" + js::num_u64(l.count) + "}";
    o += ",\"pulses_missed\":" + js::num_u64(s.pulses_missed);
    o += ",\"starlink_connected\":" + std::string(s.starlink_connected ? "true" : "false");
    o += ",\"vehicle_connected\":" + std::string(s.vehicle_connected ? "true" : "false");
    o += ",\"event_count\":" + js::num_u64(s.event_count);
    o += ",\"events_in_memory\":" + js::num_u64(s.events.size());
    o += ",\"blackbox_path\":";
    js::append_escaped(o, g_cfg.log_path);
    o += ",\"blackbox_write_errors\":" + js::num_u64(s.blackbox_write_errors);
    o += ",\"device_read_timeouts\":" + js::num_u64(s.device_read_timeouts);
    o += ",\"mlockall\":" + std::string(s.mlockall_ok ? "true" : "false");
    o += ",\"capture_path\":";
    js::append_escaped(o, g_cfg.capture_path);
    o += ",\"capture_enabled\":" + std::string(g_cfg.capture_enabled && g_capture_fd >= 0 ? "true" : "false");
    o += ",\"capture_bytes\":" + js::num_u64(s.capture_bytes);
    o += ",\"capture_lines\":" + js::num_u64(s.capture_lines);
    o += ",\"capture_write_errors\":" + js::num_u64(s.capture_errors);
    o += ",\"reports_count\":" + js::num_u64(s.reports.size());
    o += ",\"reports_path\":";
    js::append_escaped(o, g_cfg.reports_path);
    o += ",\"reports_write_errors\":" + js::num_u64(s.reports_write_errors);
    o += ",\"sched_policy\":";
    o += s.sched_policy == SCHED_FIFO ? "\"SCHED_FIFO\"" : (s.sched_policy == SCHED_RR ? "\"SCHED_RR\"" : "\"other\"");
    o += ",\"sched_priority\":" + std::to_string(s.sched_prio);
    o += ",\"chid\":" + std::to_string(s.chid);
    o += ",\"threads\":[" + rt::sched_json("rt_loop", s.loop_sched) + "," +
         rt::sched_json("io_writer", s.writer_sched) + "," + rt::sched_json("http", s.http_sched) + "]";
    o += ",\"write_queue\":{\"depth\":" + js::num_u64(wq_depth) +
         ",\"peak\":" + js::num_u64(s.write_queue_peak) +
         ",\"max\":" + js::num_u64(kWriteQueueMax) +
         ",\"dropped\":" + js::num_u64(s.write_queue_dropped) + "}";
    o += ",\"data_ready\":{\"name\":";
    o += s.name_attached ? std::string("\"") + starpulse::ipc::kMonitorName + "\"" : std::string("null");
    o += ",\"pulses\":" + js::num_u64(s.data_ready_pulses);
    o += ",\"handoff\":" + us_stats_json(stats_of(s.handoff_us));
    o += ",\"dish_sample_age_at_tick\":" + us_stats_json(stats_of(s.sample_age_us)) + "}";
    o += ",\"cycles_per_sec\":" + js::num_u64(tmg::cycles_per_sec());
    o += ",\"uptime_s\":" + js::num(static_cast<double>(mono_ns() - g_start_mono_ns) / 1e9);
    // Time gap between the GPS fix and the dish sample read on the same 250 ms tick.
    // Only ticks where both devices were live and both timestamps were present count.
    o += ",\"gps_dish_skew\":" + skew_json(stats_of(s.gps_skew_us),
                                            "vehicle fix_utc_ms vs starlink polled_at_unix_ms",
                                            s.gps_skew_has_last, s.gps_skew_last_ms);
    o += ",\"vehicle_rx_dish_skew\":" + skew_json(stats_of(s.rx_skew_us),
                                                  "vehicle received_at_unix_ms vs starlink polled_at_unix_ms (QNX clock)",
                                                  false, 0.0);
    o += "}";
    pthread_mutex_unlock(&g_mutex);
    return o;
}

std::string events_json() {
    pthread_mutex_lock(&g_mutex);
    std::string o = "[";
    for (std::size_t i = 0; i < g_shared.events.size(); ++i) {
        if (i) o += ",";
        o += g_shared.events[i];
    }
    o += "]";
    pthread_mutex_unlock(&g_mutex);
    return o;
}

std::string doc_copy(const std::string Shared::*member) {
    pthread_mutex_lock(&g_mutex);
    std::string s = g_shared.*member;
    pthread_mutex_unlock(&g_mutex);
    return s;
}

void send_all(int fd, const std::string& s) {
    std::size_t off = 0;
    while (off < s.size()) {
        const ssize_t w = send(fd, s.data() + off, s.size() - off, MSG_NOSIGNAL);
        if (w < 0 && errno == EINTR) continue;
        if (w <= 0) return;
        off += static_cast<std::size_t>(w);
    }
}

void respond_ct(int fd, int code, const char* reason, const char* ctype, const std::string& body,
                bool head) {
    std::string h = "HTTP/1.1 " + std::to_string(code) + " " + reason + "\r\n";
    h += "Content-Type: ";
    h += ctype;
    h += "\r\n";
    h += "Access-Control-Allow-Origin: *\r\n";
    h += "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n";
    h += "Access-Control-Allow-Headers: *\r\n";
    h += "Cache-Control: no-store\r\n";
    h += "Connection: close\r\n";
    h += "Content-Length: " + std::to_string(body.size()) + "\r\n\r\n";
    if (!head) h += body;
    send_all(fd, h);
}

void respond(int fd, int code, const char* reason, const std::string& body, bool head) {
    respond_ct(fd, code, reason, "application/json", body, head);
}

// Stream the committed part of the drive capture file (never loaded whole
// into memory: it can be tens of MB after a long drive).
// sel: optional drive-session window (?from_ms=&to_ms=) and/or suffix range
// ("Range: bytes=-N"). With neither, the whole committed file is streamed as before.
void respond_capture(int fd, bool head, const starpulse::capture_select::Options& sel = starpulse::capture_select::Options()) {
    int rfd = -1;
    std::uint64_t size = 0;
    pthread_mutex_lock(&g_capture_mutex);  // capture_write() rotates under this lock
    if (g_cfg.capture_enabled) {
        rfd = open(g_cfg.capture_path.c_str(), O_RDONLY);
        size = g_capture_committed;
        struct stat st;
        std::memset(&st, 0, sizeof(st));
        if (rfd >= 0 && fstat(rfd, &st) == 0 && static_cast<std::uint64_t>(st.st_size) < size) {
            size = static_cast<std::uint64_t>(st.st_size);
        }
    }
    pthread_mutex_unlock(&g_capture_mutex);
    if (rfd < 0 || size == 0) {
        if (rfd >= 0) close(rfd);
        respond(fd, 404, "Not Found",
                "{\"error\":\"no_capture_yet\",\"detail\":\"no live /dev/starlink or /dev/vehicle tick recorded\"}",
                head);
        return;
    }
    if (sel.selective()) {
        // Read the committed bytes, keep the lines in the window, and if a suffix
        // range is given keep only the END of those lines (whole lines only).
        starpulse::capture_select::Selector selector(sel);
        char buf[65536];
        std::uint64_t left = size;
        while (left > 0) {
            const std::size_t want = left < sizeof(buf) ? static_cast<std::size_t>(left) : sizeof(buf);
            const ssize_t n = read(rfd, buf, want);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            selector.feed(buf, static_cast<std::size_t>(n));
            left -= static_cast<std::uint64_t>(n);
        }
        close(rfd);
        selector.finish();
        const std::string body = selector.body();
        const bool partial = sel.has_tail && selector.dropped_bytes() > 0;
        std::string h = partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n";
        h += "Content-Type: application/x-ndjson\r\n";
        h += "Access-Control-Allow-Origin: *\r\n";
        h += "Cache-Control: no-store\r\n";
        h += "Connection: close\r\n";
        h += "Accept-Ranges: bytes\r\n";
        // Tells the client this server understood from_ms/to_ms/Range (an older
        // outage_monitor ignores them and answers 200 with the whole file).
        h += "X-StarPulse-Capture-Select: 1\r\n";
        if (partial) {
            const std::uint64_t total = selector.selected_bytes();
            const std::uint64_t start = selector.dropped_bytes();
            h += "Content-Range: bytes " + std::to_string(start) + "-" + std::to_string(total - 1) + "/" +
                 std::to_string(total) + "\r\n";
        }
        h += "Content-Length: " + std::to_string(body.size()) + "\r\n\r\n";
        send_all(fd, h);
        if (!head) send_all(fd, body);
        return;
    }
    std::string h = "HTTP/1.1 200 OK\r\n";
    h += "Content-Type: application/x-ndjson\r\n";
    h += "Content-Disposition: attachment; filename=\"starpulse_drive_capture.jsonl\"\r\n";
    h += "Access-Control-Allow-Origin: *\r\n";
    h += "Cache-Control: no-store\r\n";
    h += "Connection: close\r\n";
    h += "Content-Length: " + std::to_string(size) + "\r\n\r\n";
    send_all(fd, h);
    if (!head) {
        char buf[8192];
        std::uint64_t left = size;
        while (left > 0) {
            const std::size_t want = left < sizeof(buf) ? static_cast<std::size_t>(left) : sizeof(buf);
            const ssize_t n = read(rfd, buf, want);
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) break;
            send_all(fd, std::string(buf, static_cast<std::size_t>(n)));
            left -= static_cast<std::uint64_t>(n);
        }
    }
    close(rfd);
}

// Case-insensitive "Name: value" lookup in the header block; returns "" if absent.
std::string header_value(const std::string& head, const char* name) {
    const std::string n = std::string("\r\n") + name + ":";
    std::string lower = head;
    for (char& c : lower) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    std::string ln = n;
    for (char& c : ln) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    const std::size_t p = lower.find(ln);
    if (p == std::string::npos) return "";
    std::size_t b = p + ln.size();
    const std::size_t e = head.find("\r\n", b);
    while (b < head.size() && (head[b] == ' ' || head[b] == '\t')) ++b;
    return head.substr(b, (e == std::string::npos ? head.size() : e) - b);
}

// POST /reports: bounded, validated, then stored. `req` holds the headers and any body bytes read so far.
void handle_post_report(int fd, const std::string& req) {
    const std::size_t hend = req.find("\r\n\r\n");
    if (hend == std::string::npos) {
        respond(fd, 400, "Bad Request", "{\"error\":\"bad_request\"}", false);
        return;
    }
    const std::string head = req.substr(0, hend + 2);
    const std::string cl = header_value(head, "content-length");
    char* endp = nullptr;
    const unsigned long long len = cl.empty() ? 0ULL : std::strtoull(cl.c_str(), &endp, 10);
    if (cl.empty() || endp == cl.c_str() || len == 0) {
        respond(fd, 411, "Length Required", "{\"error\":\"content_length_required\"}", false);
        return;
    }
    if (len > kMaxReportBytes) {
        pthread_mutex_lock(&g_mutex);
        ++g_shared.reports_rejected;
        pthread_mutex_unlock(&g_mutex);
        respond(fd, 413, "Payload Too Large", "{\"error\":\"too_large\",\"max_bytes\":65536}", false);
        return;
    }
    std::string body = req.substr(hend + 4);
    char buf[4096];
    while (body.size() < len) {
        const ssize_t n = recv(fd, buf, sizeof(buf), 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        body.append(buf, static_cast<std::size_t>(n));
        if (body.size() > kMaxReportBytes) break;
    }
    if (body.size() < len) {
        respond(fd, 400, "Bad Request", "{\"error\":\"incomplete_body\"}", false);
        return;
    }
    body.resize(static_cast<std::size_t>(len));
    std::string id;
    const std::string why = validate_report(body, id);
    if (!why.empty()) {
        pthread_mutex_lock(&g_mutex);
        ++g_shared.reports_rejected;
        pthread_mutex_unlock(&g_mutex);
        std::string o = "{\"error\":\"invalid_report\",\"reason\":";
        js::append_escaped(o, why);
        o += "}";
        respond(fd, 400, "Bad Request", o, false);
        return;
    }
    const bool persisted = reports_store(id, body);
    sp_log(false, "drive report stored id=%s bytes=%zu persisted=%d", id.c_str(), body.size(), persisted ? 1 : 0);
    std::string o = "{\"ok\":true,\"id\":";
    js::append_escaped(o, id);
    o += std::string(",\"persisted\":") + (persisted ? "true" : "false") + "}";
    respond(fd, 201, "Created", o, false);
}

void* http_conn_main(void* arg) {
    const int fd = static_cast<int>(reinterpret_cast<std::intptr_t>(arg));
    timeval tv{};
    tv.tv_sec = 2;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));

    std::string req;
    char buf[2048];
    while (req.find("\r\n\r\n") == std::string::npos && req.size() < 16384) {
        const ssize_t n = recv(fd, buf, sizeof(buf), 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        req.append(buf, static_cast<std::size_t>(n));
    }
    const std::size_t eol = req.find("\r\n");
    const std::string line = req.substr(0, eol == std::string::npos ? req.size() : eol);
    const std::size_t sp1 = line.find(' ');
    const std::size_t sp2 = sp1 == std::string::npos ? std::string::npos : line.find(' ', sp1 + 1);
    if (sp1 == std::string::npos || sp2 == std::string::npos) {
        if (!req.empty()) respond(fd, 400, "Bad Request", "{\"error\":\"bad_request\"}", false);
        close(fd);
        return nullptr;
    }
    const std::string method = line.substr(0, sp1);
    std::string path = line.substr(sp1 + 1, sp2 - sp1 - 1);
    const std::size_t q = path.find('?');
    std::string query;
    if (q != std::string::npos) {
        query = path.substr(q + 1);
        path.resize(q);
    }
    while (path.size() > 1 && path.back() == '/') path.pop_back();

    const bool head = method == "HEAD";
    if (method == "POST" && path == "/reports") {
        handle_post_report(fd, req);
    } else if (method == "OPTIONS") {
        respond(fd, 204, "No Content", "", true);
    } else if (method != "GET" && !head) {
        respond(fd, 405, "Method Not Allowed", "{\"error\":\"method_not_allowed\"}", false);
    } else if (path == "/starlink") {
        respond(fd, 200, "OK", doc_copy(&Shared::starlink_doc), head);
    } else if (path == "/vehicle") {
        respond(fd, 200, "OK", doc_copy(&Shared::vehicle_doc), head);
    } else if (path == "/events") {
        respond(fd, 200, "OK", events_json(), head);
    } else if (path == "/metrics") {
        respond(fd, 200, "OK", metrics_json(), head);
    } else if (path == "/reports") {
        respond(fd, 200, "OK", reports_json(), head);
    } else if (path == "/health") {
        respond(fd, 200, "OK", "{\"ok\":true,\"service\":\"starpulse_outage_monitor\"}", head);
    } else if (path == "/capture") {
        starpulse::capture_select::Options sel;
        starpulse::capture_select::parse_query(query, sel);
        starpulse::capture_select::parse_suffix_range(header_value(req, "Range"), sel);
        respond_capture(fd, head, sel);
    } else if (path == "/" || path == "/index.html" || path.empty()) {
        respond_ct(fd, 200, "OK", "text/html; charset=utf-8", std::string(starpulse::kDashboardHtml),
                   head);
    } else {
        respond(fd, 404, "Not Found",
                "{\"error\":\"not_found\",\"endpoints\":[\"/\",\"/starlink\",\"/vehicle\",\"/events\","
                "\"/metrics\",\"/health\",\"/capture\",\"/reports\"]}",
                head);
    }
    shutdown(fd, SHUT_WR);
    close(fd);
    return nullptr;
}

int g_listen_fd = -1;

void* http_main(void*) {
    const rt::SchedInfo me = rt::self_sched();
    pthread_mutex_lock(&g_mutex);
    g_shared.http_sched = me;
    pthread_mutex_unlock(&g_mutex);
    for (;;) {
        const int c = accept(g_listen_fd, nullptr, nullptr);
        if (c < 0) {
            if (errno != EINTR) {
                timespec ts{0, 50000000L};
                nanosleep(&ts, nullptr);
            }
            continue;
        }
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_t th{};
        if (pthread_create(&th, &attr, http_conn_main,
                           reinterpret_cast<void*>(static_cast<std::intptr_t>(c))) != EOK) {
            close(c);
        }
        pthread_attr_destroy(&attr);
    }
    return nullptr;
}

int open_http(std::uint16_t port) {
    const int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    addr.sin_port = htons(port);
    if (bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 || listen(fd, 32) != 0) {
        std::fprintf(stderr, "outage_monitor: HTTP bind/listen 0.0.0.0:%u: %s\n",
                     static_cast<unsigned>(port), std::strerror(errno));
        close(fd);
        return -1;
    }
    return fd;
}

// ------------------------------------------------------------------ args

void usage(const char* argv0) {
    std::fprintf(stderr,
                 "usage: %s [--http-port <port>] [--log <path>] [--period-ms <ms>] [--prio <n>]\n"
                 "          [--starlink <path>] [--vehicle <path>] [--shock-g <g>]\n"
                 "          [--shock-min-mph <mph>] [--ticks <n>] [--capture <path>] [--no-capture]\n"
                 "          [--reports <path>] [--writer-prio <n>]\n"
                 "  --http-port      HTTP bridge port (default 9202)\n"
                 "  --log            black-box JSONL path (default /tmp/starpulse_blackbox.jsonl)\n"
                 "  --period-ms      timer pulse period (default 250)\n"
                 "  --prio           SCHED_FIFO priority of the loop thread (default 18)\n"
                 "  --starlink       dish document path (default /dev/starlink)\n"
                 "  --vehicle        vehicle document path (default /dev/vehicle)\n"
                 "  --shock-g        ROAD_SHOCK_GFORCE threshold (default 1.65)\n"
                 "  --shock-min-mph  minimum speed for a road shock, 0 = any (default 3)\n"
                 "  --ticks          exit after n ticks (default 0 = run forever)\n"
                 "  --capture        live drive-capture JSONL path (default /tmp/starpulse_drive_capture.jsonl)\n"
                 "  --no-capture     disable the drive capture and GET /capture\n"
                 "  --reports        Drive Reports JSON-lines file (default /tmp/starpulse_drive_reports.jsonl)\n"
                 "  --writer-prio    SCHED_FIFO priority of the disk writer thread (default 12, 0 = default)\n",
                 argv0);
}

bool parse_args(int argc, char** argv, Config& cfg) {
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        auto need = [&](const char* name) -> const char* {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "%s: %s needs a value\n", argv[0], name);
                return nullptr;
            }
            return argv[++i];
        };
        auto as_long = [&](const char* v, long lo, long hi, long& out) {
            if (v == nullptr) return false;
            char* end = nullptr;
            const long x = std::strtol(v, &end, 10);
            if (end == v || *end != '\0' || x < lo || x > hi) {
                std::fprintf(stderr, "%s: bad value for %s (%ld..%ld)\n", argv[0], a.c_str(), lo, hi);
                return false;
            }
            out = x;
            return true;
        };
        auto as_double = [&](const char* v, double lo, double hi, double& out) {
            if (v == nullptr) return false;
            char* end = nullptr;
            const double x = std::strtod(v, &end);
            if (end == v || *end != '\0' || !(x >= lo && x <= hi)) {
                std::fprintf(stderr, "%s: bad value for %s\n", argv[0], a.c_str());
                return false;
            }
            out = x;
            return true;
        };
        long x = 0;
        if (a == "--http-port") {
            if (!as_long(need("--http-port"), 1, 65535, x)) return false;
            cfg.http_port = static_cast<std::uint16_t>(x);
        } else if (a == "--log") {
            const char* v = need("--log");
            if (v == nullptr) return false;
            cfg.log_path = v;
        } else if (a == "--capture") {
            const char* v = need("--capture");
            if (v == nullptr) return false;
            cfg.capture_path = v;
        } else if (a == "--reports") {
            const char* v = need("--reports");
            if (v == nullptr) return false;
            cfg.reports_path = v;
        } else if (a == "--no-capture") {
            cfg.capture_enabled = false;
        } else if (a == "--period-ms") {
            if (!as_long(need("--period-ms"), 10, 60000, x)) return false;
            cfg.period_ms = x;
        } else if (a == "--prio") {
            if (!as_long(need("--prio"), 1, 255, x)) return false;
            cfg.prio = static_cast<int>(x);
        } else if (a == "--writer-prio") {
            if (!as_long(need("--writer-prio"), 0, 255, x)) return false;
            cfg.writer_prio = static_cast<int>(x);
        } else if (a == "--starlink") {
            const char* v = need("--starlink");
            if (v == nullptr) return false;
            cfg.starlink_path = v;
        } else if (a == "--vehicle") {
            const char* v = need("--vehicle");
            if (v == nullptr) return false;
            cfg.vehicle_path = v;
        } else if (a == "--shock-g") {
            if (!as_double(need("--shock-g"), 0.1, 50.0, cfg.shock_g)) return false;
        } else if (a == "--shock-min-mph") {
            if (!as_double(need("--shock-min-mph"), 0.0, 500.0, cfg.shock_min_mph)) return false;
        } else if (a == "--ticks") {
            if (!as_long(need("--ticks"), 0, 100000000, x)) return false;
            cfg.ticks = static_cast<unsigned long>(x);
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

}  // namespace

int main(int argc, char** argv) {
    signal(SIGPIPE, SIG_IGN);
    if (!parse_args(argc, argv, g_cfg)) {
        usage(argv[0]);
        return EXIT_FAILURE;
    }
    g_start_mono_ns = mono_ns();
    rt::init_pi_mutex(&g_mutex);
    rt::init_pi_mutex(&g_wq_mutex);
    rt::init_pi_mutex(&g_capture_mutex);
    slog_init();

    g_blackbox_fd = open(g_cfg.log_path.c_str(), O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (g_blackbox_fd < 0) {
        sp_log(true, "cannot open black box %s: %s (incidents stay in memory)",
             g_cfg.log_path.c_str(), std::strerror(errno));
    }

    capture_open();
    reports_load();

    g_shared.starlink_doc = unavailable_doc("awaiting_first_tick", g_cfg.starlink_path, "");
    g_shared.vehicle_doc = unavailable_doc("awaiting_first_tick", g_cfg.vehicle_path, "");
    g_shared.jitter_us.reserve(kStatsWindow);
    g_shared.loop_us.reserve(kStatsWindow);

    // io_writer: background disk band (SCHED_FIFO --writer-prio, default 12),
    // created explicitly so it never inherits the loop's priority.
    pthread_t writer{};
    if (rt::create_thread(&writer, "om_io_writer", writer_main, nullptr, SCHED_FIFO,
                          g_cfg.writer_prio, false, "outage_monitor") != EOK) {
        std::fprintf(stderr, "outage_monitor: pthread_create(io_writer) failed\n");
        return EXIT_FAILURE;
    }

    // HTTP bridge before the priority bump, so it keeps the default priority
    // instead of inheriting the real-time loop's SCHED_FIFO priority.
    g_listen_fd = open_http(g_cfg.http_port);
    if (g_listen_fd < 0) return EXIT_FAILURE;
    pthread_t http{};
    if (rt::create_thread(&http, "om_http", http_main, nullptr, SCHED_OTHER, 0, false,
                          "outage_monitor") != EOK) {
        std::fprintf(stderr, "outage_monitor: pthread_create(http) failed\n");
        return EXIT_FAILURE;
    }

    // Real-time loop thread = main thread: SCHED_FIFO at --prio, set with the
    // QNX-native SchedSet() and read back with SchedGet().
    pthread_setname_np(pthread_self(), "om_rt_loop");
    const int src = rt::set_self(SCHED_FIFO, g_cfg.prio);
    if (src != EOK) {
        sp_log(true, "SCHED_FIFO priority %d not granted (%s); run as root for real-time",
             g_cfg.prio, std::strerror(src));
    }
    const rt::SchedInfo loop_sched = rt::self_sched();
    const int policy = loop_sched.policy;
    const int cur_prio = loop_sched.priority;

    // Lock current and future pages. Non-fatal: a failure (e.g. without the
    // PROCMGR_AID_MEM_LOCK ability) is logged and the loop runs on regardless.
    // On QNX SDP 8.0 the documented behaviour is that all memory is already locked
    // and mlockall() always returns 0, so this states the intent explicitly.
    bool mem_locked = false;
    if (mlockall(MCL_CURRENT | MCL_FUTURE) == 0) {
        mem_locked = true;
    } else {
        const int merr = errno;
        sp_log(true, "mlockall(MCL_CURRENT|MCL_FUTURE) failed (%s); continuing unlocked",
               std::strerror(merr));
    }

    // Register the pulse channel by name so starlink_rm can name_open() it
    // and send data-ready pulses. name_attach() creates the channel; if it
    // fails (e.g. no permission for /dev/name/local) fall back to a plain
    // ChannelCreate(0): the 250 ms timer loop works the same either way.
    // Neither channel uses _NTO_CHF_FIXED_PRIORITY.
    name_attach_t* named = name_attach(nullptr, starpulse::ipc::kMonitorName, 0);
    int chid = -1;
    if (named != nullptr) {
        chid = named->chid;
    } else {
        sp_log(true, "name_attach(\"%s\") failed (%s); data-ready pulses off, timer only",
               starpulse::ipc::kMonitorName, std::strerror(errno));
        chid = ChannelCreate(0);
    }
    if (chid == -1) {
        std::fprintf(stderr, "outage_monitor: ChannelCreate failed: %s\n", std::strerror(errno));
        return EXIT_FAILURE;
    }
    const int coid = ConnectAttach(0, 0, chid, _NTO_SIDE_CHANNEL, 0);
    if (coid == -1) {
        std::fprintf(stderr, "outage_monitor: ConnectAttach failed: %s\n", std::strerror(errno));
        return EXIT_FAILURE;
    }
    struct sigevent ev;
    std::memset(&ev, 0, sizeof(ev));
    const int pulse_code = starpulse::ipc::kPulseHeartbeat;
    SIGEV_PULSE_INIT(&ev, coid, g_cfg.prio, pulse_code, 0);
    timer_t timer_id{};
    if (timer_create(CLOCK_MONOTONIC, &ev, &timer_id) == -1) {
        std::fprintf(stderr, "outage_monitor: timer_create failed: %s\n", std::strerror(errno));
        return EXIT_FAILURE;
    }
    itimerspec its{};
    its.it_value.tv_sec = g_cfg.period_ms / 1000;
    its.it_value.tv_nsec = (g_cfg.period_ms % 1000) * 1000000L;
    its.it_interval = its.it_value;
    if (timer_settime(timer_id, 0, &its, nullptr) == -1) {
        std::fprintf(stderr, "outage_monitor: timer_settime failed: %s\n", std::strerror(errno));
        return EXIT_FAILURE;
    }

    pthread_mutex_lock(&g_mutex);
    g_shared.sched_policy = policy;
    g_shared.sched_prio = cur_prio;
    g_shared.mlockall_ok = mem_locked;
    g_shared.loop_sched = loop_sched;
    g_shared.chid = chid;
    g_shared.name_attached = named != nullptr;
    pthread_mutex_unlock(&g_mutex);

    sp_log(false, "running: pulse every %ld ms on chid %d (%s prio %d), HTTP 0.0.0.0:%u, black box %s, mlockall %s",
         g_cfg.period_ms, chid, policy == SCHED_FIFO ? "SCHED_FIFO" : "non-FIFO", cur_prio,
         static_cast<unsigned>(g_cfg.http_port), g_cfg.log_path.c_str(),
         mem_locked ? "ok" : "failed");
    sp_log(false, "rt_loop thread %s; data-ready pulses %s",
           rt::describe(loop_sched).c_str(),
           named != nullptr ? "on (name \"starpulse_monitor\")" : "off");
    std::fflush(stdout);

    const double period_us = static_cast<double>(g_cfg.period_ms) * 1000.0;
    std::uint64_t prev_cycles = 0;
    std::uint64_t tick = 0;
    // Receive buffer: a pulse, or the header of a message (name_open()
    // sends _IO_CONNECT to a name_attach()ed channel and expects a reply).
    union LoopMsg {
        struct _pulse pulse;
        std::uint16_t type;
        char raw[64];
    };
    for (;;) {
        LoopMsg msg;
        std::memset(&msg, 0, sizeof(msg));
        const rcvid_t rcvid = MsgReceive(chid, &msg, sizeof(msg), nullptr);
        if (rcvid == -1) {
            if (errno == EINTR) continue;
            std::fprintf(stderr, "outage_monitor: MsgReceive failed: %s\n", std::strerror(errno));
            return EXIT_FAILURE;
        }
        if (rcvid > 0) {
            // A message, not a pulse: accept name_open() connects, refuse anything else.
            if (msg.type == _IO_CONNECT) {
                MsgReply(rcvid, EOK, nullptr, 0);
            } else {
                MsgError(rcvid, ENOSYS);
            }
            continue;
        }
        const struct _pulse& pulse = msg.pulse;
        if (pulse.code == _PULSE_CODE_DISCONNECT) {
            ConnectDetach(pulse.scoid);  // a name_open() client went away
            continue;
        }
        if (pulse.code == starpulse::ipc::kPulseDishSampleReady) {
            // Hand-off latency: sender put the low 32 bits of its ClockCycles()
            // in the pulse value (same CPU counter on this machine).
            const std::uint32_t sent = static_cast<std::uint32_t>(pulse.value.sival_int);
            const std::uint32_t now32 = static_cast<std::uint32_t>(ClockCycles());
            const std::uint32_t d = now32 - sent;
            const std::uint64_t now_mono = mono_ns();
            pthread_mutex_lock(&g_mutex);
            ++g_shared.data_ready_pulses;
            g_shared.last_data_ready_mono = now_mono;
            if (d < tmg::cycles_per_sec()) {
                ring_push(g_shared.handoff_us, g_shared.handoff_next, tmg::cycles_to_us(d));
            }
            pthread_mutex_unlock(&g_mutex);
            continue;
        }
        if (pulse.code != pulse_code) continue;

        TickInfo t;
        t.cycles = ClockCycles();
        t.mono = mono_ns();
        t.unix_ms = unix_ms();
        t.tick = ++tick;
        std::uint64_t missed = 0;
        if (prev_cycles != 0) {
            t.interval_us = tmg::cycles_to_us(t.cycles - prev_cycles);
            t.jitter_us = std::fabs(t.interval_us - period_us);
            if (t.interval_us > 1.5 * period_us) {
                missed = static_cast<std::uint64_t>(t.interval_us / period_us + 0.5) - 1;
            }
        }
        prev_cycles = t.cycles;

        // Read both resource managers (MsgSend IPC on QNX).
        std::string dish_doc, veh_doc, err;
        const bool dish_read = read_device(g_cfg.starlink_path, dish_doc, err);
        if (!dish_read) dish_doc = unavailable_doc("starlink_rm_unavailable", g_cfg.starlink_path, err);
        err.clear();
        const bool veh_read = read_device(g_cfg.vehicle_path, veh_doc, err);
        if (!veh_read) veh_doc = unavailable_doc("vehicle_rm_unavailable", g_cfg.vehicle_path, err);
        t.read_us = tmg::cycles_to_us(ClockCycles() - t.cycles);

        js::Value dish_root, veh_root;
        const bool dish_ok = dish_read && js::parse(dish_doc, dish_root) && dish_root.is_object();
        const bool veh_ok = veh_read && js::parse(veh_doc, veh_root) && veh_root.is_object();
        if (dish_read && !dish_ok) dish_doc = unavailable_doc("starlink_rm_bad_json", g_cfg.starlink_path, "");
        if (veh_read && !veh_ok) veh_doc = unavailable_doc("vehicle_rm_bad_json", g_cfg.vehicle_path, "");
        const DishView dv = dish_ok ? view_dish(dish_root) : DishView{};
        const VehicleView vv = veh_ok ? view_vehicle(veh_root) : VehicleView{};
        const std::string served_dish = dish_ok ? flatten_starlink(dish_doc, dish_root) : dish_doc;

        // Same-tick GPS-to-dish skew: both timestamps come from the documents read above.
        double dish_ms = 0.0, fix_ms = 0.0, rx_ms = 0.0;
        const bool both_live = dv.readable && dv.connected && vv.readable && vv.connected;
        const bool has_dish_t = both_live && js::get_number(dish_root.get("polled_at_unix_ms"), dish_ms);
        const bool has_fix_t = has_dish_t && js::get_number(veh_root.get("fix_utc_ms"), fix_ms) && fix_ms > 0.0;
        const bool has_rx_t = has_dish_t && js::get_number(veh_root.get("received_at_unix_ms"), rx_ms) && rx_ms > 0.0;

        pthread_mutex_lock(&g_mutex);
        g_shared.starlink_doc = served_dish;
        g_shared.vehicle_doc = veh_doc;
        g_shared.starlink_connected = dv.readable && dv.connected;
        g_shared.vehicle_connected = vv.readable && vv.connected;
        if (has_fix_t) {
            ring_push(g_shared.gps_skew_us, g_shared.gps_skew_next, std::fabs(dish_ms - fix_ms) * 1000.0);
            g_shared.gps_skew_last_ms = dish_ms - fix_ms;
            g_shared.gps_skew_has_last = true;
        }
        if (has_rx_t) ring_push(g_shared.rx_skew_us, g_shared.rx_skew_next, std::fabs(dish_ms - rx_ms) * 1000.0);
        pthread_mutex_unlock(&g_mutex);

        detect(t, dv, vv, dish_doc, veh_doc);
        capture_tick(t, dv.readable && dv.connected, served_dish, vv.readable && vv.connected, veh_doc);

        const double loop_us = tmg::cycles_to_us(ClockCycles() - t.cycles);
        pthread_mutex_lock(&g_mutex);
        g_shared.tick_count = t.tick;
        g_shared.pulses_missed += missed;
        if (g_shared.last_data_ready_mono != 0 && t.mono >= g_shared.last_data_ready_mono) {
            ring_push(g_shared.sample_age_us, g_shared.sample_age_next,
                      static_cast<double>(t.mono - g_shared.last_data_ready_mono) / 1000.0);
        }
        if (t.jitter_us >= 0) ring_push(g_shared.jitter_us, g_shared.jitter_next, t.jitter_us);
        ring_push(g_shared.loop_us, g_shared.loop_next, loop_us);
        pthread_mutex_unlock(&g_mutex);

        if (g_cfg.ticks != 0 && t.tick >= g_cfg.ticks) {
            writer_stop(writer);  // drain queued black-box / capture lines first
            std::fputs(metrics_json().c_str(), stdout);
            std::fputc('\n', stdout);
            std::fflush(stdout);
            timer_delete(timer_id);
            ConnectDetach(coid);
            if (named != nullptr) {
                name_detach(named, 0);
            } else {
                ChannelDestroy(chid);
            }
            if (g_blackbox_fd >= 0) close(g_blackbox_fd);
            if (g_capture_fd >= 0) close(g_capture_fd);
            return EXIT_SUCCESS;
        }
    }
}
