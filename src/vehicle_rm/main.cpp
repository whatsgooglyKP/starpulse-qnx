#ifndef _QNX_SOURCE
#define _QNX_SOURCE
#endif
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

// vehicle_rm — QNX 8.0 resource manager mounting /dev/vehicle
//
// A UDP listener thread (default 0.0.0.0:9201) receives the live JSON
// GPS / IMU frames streamed at 10 Hz by the StarPulse Pixel 10 companion
// app (VehicleTelemetryStreamer.kt). Each datagram must be one JSON object;
// it is validated, stamped with the QNX receive time (CLOCK_REALTIME ms,
// CLOCK_MONOTONIC ns and ClockCycles()), normalised to stable key names,
// and published as the latest snapshot. Values are copied verbatim from the
// packet; anything the phone did not send is JSON null — never invented.
//
//   never received any frame  -> {"connected":false,"status":"awaiting_pixel_telemetry","port":9201}
//   last frame older than 5 s -> {"connected":false,"status":"stale_pixel_telemetry",...}
//   otherwise                 -> {"connected":true,"status":"live",...}
//
// Usage:
//   vehicle_rm [--port <udp>] [--stale-ms <ms>] [--once [--timeout-ms <ms>]]
//              [--mirror <file> [--mirror-ms <ms>]] [--prio <n>]
//     --port        UDP listen port (default 9201)
//     --stale-ms    age after which the feed is reported stale (default 5000)
//     --once        wait for one valid Pixel frame, print /dev/vehicle JSON,
//                   exit 0 if one arrived else 1 (no mount, no root needed)
//     --timeout-ms  how long --once waits (default 10000)
//     --mirror      also write the current /dev/vehicle JSON to <file>
//                   (atomic rename) every --mirror-ms (default 250); handy
//                   for host-side testing and for tailing from a shell
//     --prio        SCHED_FIFO priority of the UDP ingest thread (default 20,
//                   0 = default scheduling)
//
// Real-time (see src/common/rt_sched.hpp):
//   * The UDP ingest thread is the highest StarPulse band, SCHED_FIFO 20
//     (PTHREAD_EXPLICIT_SCHED at creation), so each Pixel datagram is
//     stamped with ClockCycles() / CLOCK_MONOTONIC as soon as recvfrom()
//     returns, not after other threads get the CPU. At 10 Hz it is idle
//     (blocked in poll) almost all of the time.
//   * The --mirror writer stays at the default priority (background band).
//   * The dispatch (main) thread serving /dev/vehicle stays at the default
//     priority; its channel has no _NTO_CHF_FIXED_PRIORITY, so each read()
//     runs at the reader's priority (client-driven priority inheritance).
//   * g_mutex (ingest <-> io_read <-> mirror) is a PTHREAD_PRIO_INHERIT mutex.

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <map>
#include <string>
#include <utility>

#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>
#include <sys/iofunc.h>
#include <sys/dispatch.h>
#include <sys/neutrino.h>

#include "ipc_protocol.hpp"
#include "mini_json.hpp"
#include "rt_sched.hpp"

namespace {

namespace js = starpulse::json;

struct Config {
    std::uint16_t port = 9201;
    long stale_ms = 5000;
    bool once = false;
    long timeout_ms = 10000;
    std::string mirror_path;
    long mirror_ms = 250;
    int prio = starpulse::rt::kPrioVehicleIngest;
};

Config g_cfg;

// Canonical /dev/vehicle key -> accepted Pixel UDP keys (compact wire names
// from VehicleTelemetryStreamer.buildPacket first, friendly aliases after).
struct FieldMap {
    const char* out;
    const char* in[3];
};

constexpr FieldMap kFields[] = {
    {"seq", {"seq", nullptr, nullptr}},
    {"timestamp_ms", {"t_ms", "timestamp_ms", nullptr}},
    {"phone_mono_ns", {"mono_ns", nullptr, nullptr}},
    {"fix", {"fix", nullptr, nullptr}},
    {"provider", {"prov", "provider", nullptr}},
    {"lat", {"lat", "latitude", nullptr}},
    {"lon", {"lon", "longitude", nullptr}},
    {"speed_mps", {"spd_mps", "speed_mps", nullptr}},
    {"speed_mph", {"spd_mph", "speed_mph", nullptr}},
    {"bearing_deg", {"brg_deg", "bearing_deg", nullptr}},
    {"altitude_m", {"alt_m", "altitude_m", nullptr}},
    {"accuracy_m", {"acc_m", "accuracy_m", nullptr}},
    {"fix_utc_ms", {"fix_utc_ms", nullptr, nullptr}},
    {"fix_age_ms", {"fix_age_ms", nullptr, nullptr}},
    {"accel_g", {"g", "accel_g", nullptr}},
    {"g_lon", {"g_lon", nullptr, nullptr}},
    {"g_lat", {"g_lat", nullptr, nullptr}},
    {"pitch_deg", {"pitch_deg", nullptr, nullptr}},
    {"roll_deg", {"roll_deg", nullptr, nullptr}},
    {"yaw_deg", {"yaw_deg", nullptr, nullptr}},
    {"yaw_rate_dps", {"yaw_rate_dps", nullptr, nullptr}},
};

struct State {
    bool ever_received = false;
    std::uint64_t last_rx_mono_ns = 0;
    std::int64_t last_rx_unix_ms = 0;
    std::uint64_t last_rx_cycles = 0;
    std::string source;             // ip:port of the sender (phone or laptop relay)
    std::string fields;             // "k":v,... canonical fields of the last frame
    std::uint64_t packets_rx = 0;
    std::uint64_t packets_rejected = 0;
    std::uint64_t seq_gaps = 0;     // frames missing according to the phone's seq counter
    bool have_seq = false;
    double last_seq = 0.0;
    std::deque<std::uint64_t> rx_times_ns;                    // last 1 s of arrivals
    std::deque<std::pair<std::uint64_t, double>> g_window;    // last 1 s of accel_g
};

// Re-initialised in main() as an explicit PTHREAD_PRIO_INHERIT mutex.
pthread_mutex_t g_mutex = PTHREAD_MUTEX_INITIALIZER;
State g_state;

std::map<const iofunc_ocb_t*, std::string> g_snapshots;
resmgr_connect_funcs_t g_connect_funcs{};
resmgr_io_funcs_t g_io_funcs{};
iofunc_attr_t g_attr{};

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

constexpr std::uint64_t kWindowNs = 1000000000ULL;

void trim_windows(State& s, std::uint64_t now) {
    while (!s.rx_times_ns.empty() && now - s.rx_times_ns.front() > kWindowNs) {
        s.rx_times_ns.pop_front();
    }
    while (!s.g_window.empty() && now - s.g_window.front().first > kWindowNs) {
        s.g_window.pop_front();
    }
}

// Build the /dev/vehicle document for "now". Caller holds g_mutex.
std::string build_json_locked(std::uint64_t now) {
    std::string o;
    o.reserve(768);
    const std::string port = std::to_string(g_cfg.port);
    if (!g_state.ever_received) {
        o = "{\"connected\":false,\"status\":\"awaiting_pixel_telemetry\",\"port\":" + port + "}";
        return o;
    }
    const std::uint64_t age_ns = now >= g_state.last_rx_mono_ns ? now - g_state.last_rx_mono_ns : 0;
    const std::uint64_t age_ms = age_ns / 1000000ULL;
    const bool stale = age_ms > static_cast<std::uint64_t>(g_cfg.stale_ms);
    trim_windows(g_state, now);

    o += stale ? "{\"connected\":false,\"status\":\"stale_pixel_telemetry\""
               : "{\"connected\":true,\"status\":\"live\"";
    o += ",\"port\":" + port;
    o += ",\"source\":";
    js::append_escaped(o, g_state.source);
    o += stale ? ",\"last_received_at_unix_ms\":" : ",\"received_at_unix_ms\":";
    o += js::num_i64(g_state.last_rx_unix_ms);
    o += ",\"rx_clock_cycles\":" + js::num_u64(g_state.last_rx_cycles);
    o += ",\"age_ms\":" + js::num_u64(age_ms);
    o += ",\"packets_rx\":" + js::num_u64(g_state.packets_rx);
    o += ",\"packets_rejected\":" + js::num_u64(g_state.packets_rejected);
    o += ",\"seq_gaps\":" + js::num_u64(g_state.seq_gaps);
    o += ",\"rx_hz_1s\":" + js::num_u64(g_state.rx_times_ns.size());
    if (stale) {
        // Last real frame, kept for context; consumers must honour connected:false.
        o += ",\"last_frame\":{" + g_state.fields + "}}";
        return o;
    }
    if (!g_state.g_window.empty()) {
        double peak = g_state.g_window.front().second;
        for (const auto& e : g_state.g_window) {
            if (e.second > peak) peak = e.second;
        }
        o += ",\"g_peak_1s\":" + js::num(peak);
    } else {
        o += ",\"g_peak_1s\":null";
    }
    o += ",";
    o += g_state.fields;
    o += "}";
    return o;
}

std::string current_json() {
    const std::uint64_t now = mono_ns();
    pthread_mutex_lock(&g_mutex);
    std::string s = build_json_locked(now);
    pthread_mutex_unlock(&g_mutex);
    return s;
}

// Validate + ingest one datagram. Returns true if it was a valid frame.
bool ingest(const char* data, std::size_t len, const sockaddr_in& from) {
    const std::uint64_t rx_cycles = ClockCycles();
    const std::uint64_t rx_mono = mono_ns();
    const std::int64_t rx_unix = unix_ms();

    std::string text(data, len);
    while (!text.empty() && (text.back() == '\n' || text.back() == '\r' || text.back() == ' ' ||
                             text.back() == '\0')) {
        text.pop_back();
    }
    js::Value root;
    std::string err;
    const bool ok = js::parse(text, root, &err) && root.is_object();

    char ip[INET_ADDRSTRLEN] = {0};
    inet_ntop(AF_INET, &from.sin_addr, ip, sizeof(ip));
    const std::string source = std::string(ip) + ":" + std::to_string(ntohs(from.sin_port));

    if (!ok) {
        pthread_mutex_lock(&g_mutex);
        const std::uint64_t n = ++g_state.packets_rejected;
        pthread_mutex_unlock(&g_mutex);
        if (n <= 5 || n % 100 == 0) {
            std::fprintf(stderr, "vehicle_rm: rejected %zu-byte datagram from %s (%s) [total %llu]\n",
                         len, source.c_str(), err.empty() ? "not a JSON object" : err.c_str(),
                         static_cast<unsigned long long>(n));
        }
        return false;
    }

    std::string fields;
    fields.reserve(512);
    double accel_g = 0.0;
    bool have_g = false;
    double seq = 0.0;
    bool have_seq = false;
    int matched = 0;
    for (const FieldMap& f : kFields) {
        const js::Value* v = nullptr;
        for (const char* key : f.in) {
            if (key == nullptr) break;
            v = root.get(key);
            if (v != nullptr) break;
        }
        if (v != nullptr) ++matched;
        if (!fields.empty()) fields += ",";
        fields += "\"";
        fields += f.out;
        fields += "\":";
        if (v == nullptr || v->is_object() || v->is_array()) {
            fields += "null";
        } else {
            fields += js::raw(text, *v);
        }
        if (v != nullptr && v->is_number()) {
            if (std::strcmp(f.out, "accel_g") == 0) { accel_g = v->num; have_g = true; }
            if (std::strcmp(f.out, "seq") == 0) { seq = v->num; have_seq = true; }
        }
    }

    if (matched == 0) {
        pthread_mutex_lock(&g_mutex);
        const std::uint64_t n = ++g_state.packets_rejected;
        pthread_mutex_unlock(&g_mutex);
        if (n <= 5 || n % 100 == 0) {
            std::fprintf(stderr, "vehicle_rm: rejected JSON object from %s with no Pixel fields\n",
                         source.c_str());
        }
        return false;
    }

    pthread_mutex_lock(&g_mutex);
    const bool first = !g_state.ever_received;
    const bool was_stale = !first && (rx_mono - g_state.last_rx_mono_ns) / 1000000ULL >
                                         static_cast<std::uint64_t>(g_cfg.stale_ms);
    g_state.ever_received = true;
    g_state.last_rx_mono_ns = rx_mono;
    g_state.last_rx_unix_ms = rx_unix;
    g_state.last_rx_cycles = rx_cycles;
    g_state.source = source;
    g_state.fields.swap(fields);
    ++g_state.packets_rx;
    if (have_seq) {
        if (g_state.have_seq && seq > g_state.last_seq + 1.0) {
            g_state.seq_gaps += static_cast<std::uint64_t>(seq - g_state.last_seq - 1.0);
        }
        g_state.last_seq = seq;
        g_state.have_seq = true;
    }
    g_state.rx_times_ns.push_back(rx_mono);
    if (have_g) g_state.g_window.emplace_back(rx_mono, accel_g);
    trim_windows(g_state, rx_mono);
    pthread_mutex_unlock(&g_mutex);

    if (first || was_stale) {
        std::fprintf(stderr, "vehicle_rm: LIVE Pixel telemetry from %s (%zu bytes)\n",
                     source.c_str(), len);
    }
    return true;
}

int open_udp(std::uint16_t port) {
    const int fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (fd < 0) {
        std::fprintf(stderr, "vehicle_rm: socket(): %s\n", std::strerror(errno));
        return -1;
    }
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    int rcvbuf = 256 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    addr.sin_port = htons(port);
    if (bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0) {
        std::fprintf(stderr, "vehicle_rm: bind(0.0.0.0:%u): %s\n", static_cast<unsigned>(port),
                     std::strerror(errno));
        close(fd);
        return -1;
    }
    return fd;
}

// Wait up to timeout_ms (-1 = forever) for one datagram; true if it was valid.
bool receive_one(int fd, int timeout_ms) {
    pollfd p{};
    p.fd = fd;
    p.events = POLLIN;
    const int pr = poll(&p, 1, timeout_ms);
    if (pr <= 0) return false;
    char buf[4096];
    sockaddr_in from{};
    socklen_t fl = sizeof(from);
    const ssize_t n = recvfrom(fd, buf, sizeof(buf), 0, reinterpret_cast<sockaddr*>(&from), &fl);
    if (n <= 0) return false;
    if (static_cast<std::size_t>(n) >= sizeof(buf)) {
        pthread_mutex_lock(&g_mutex);
        ++g_state.packets_rejected;
        pthread_mutex_unlock(&g_mutex);
        std::fprintf(stderr, "vehicle_rm: rejected oversized datagram\n");
        return false;
    }
    return ingest(buf, static_cast<std::size_t>(n), from);
}

int g_udp_fd = -1;

void* udp_main(void*) {
    std::fprintf(stderr, "vehicle_rm: UDP ingest thread %s\n",
                 starpulse::rt::describe(starpulse::rt::self_sched()).c_str());
    for (;;) {
        receive_one(g_udp_fd, -1);
    }
    return nullptr;
}

void* mirror_main(void*) {
    const std::string tmp = g_cfg.mirror_path + ".tmp";
    for (;;) {
        const std::string doc = current_json();
        const int fd = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd >= 0) {
            std::size_t off = 0;
            while (off < doc.size()) {
                const ssize_t w = write(fd, doc.data() + off, doc.size() - off);
                if (w <= 0) break;
                off += static_cast<std::size_t>(w);
            }
            close(fd);
            rename(tmp.c_str(), g_cfg.mirror_path.c_str());
        }
        timespec ts{};
        ts.tv_sec = g_cfg.mirror_ms / 1000;
        ts.tv_nsec = (g_cfg.mirror_ms % 1000) * 1000000L;
        nanosleep(&ts, nullptr);
    }
    return nullptr;
}

void usage(const char* argv0) {
    std::fprintf(stderr,
                 "usage: %s [--port <udp>] [--stale-ms <ms>] [--once [--timeout-ms <ms>]]\n"
                 "          [--mirror <file> [--mirror-ms <ms>]] [--prio <n>]\n"
                 "  --port        UDP port for Pixel 10 frames (default 9201)\n"
                 "  --stale-ms    report stale after this many ms without a frame (default 5000)\n"
                 "  --once        wait for one frame, print JSON, exit 0 if received else 1\n"
                 "  --timeout-ms  --once wait time (default 10000)\n"
                 "  --mirror      also write the /dev/vehicle JSON to <file> every --mirror-ms\n"
                 "  --prio        UDP ingest SCHED_FIFO priority (default 20, 0 = default sched)\n",
                 argv0);
}

bool parse_long(const char* v, long lo, long hi, long& out) {
    char* end = nullptr;
    const long x = std::strtol(v, &end, 10);
    if (end == v || *end != '\0' || x < lo || x > hi) return false;
    out = x;
    return true;
}

bool parse_args(int argc, char** argv, Config& cfg) {
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        auto need_value = [&](const char* name) -> const char* {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "%s: %s needs a value\n", argv[0], name);
                return nullptr;
            }
            return argv[++i];
        };
        long x = 0;
        if (a == "--port") {
            const char* v = need_value("--port");
            if (v == nullptr || !parse_long(v, 1, 65535, x)) {
                std::fprintf(stderr, "%s: bad --port\n", argv[0]);
                return false;
            }
            cfg.port = static_cast<std::uint16_t>(x);
        } else if (a == "--stale-ms") {
            const char* v = need_value("--stale-ms");
            if (v == nullptr || !parse_long(v, 100, 600000, x)) {
                std::fprintf(stderr, "%s: --stale-ms must be 100..600000\n", argv[0]);
                return false;
            }
            cfg.stale_ms = x;
        } else if (a == "--timeout-ms") {
            const char* v = need_value("--timeout-ms");
            if (v == nullptr || !parse_long(v, 1, 3600000, x)) {
                std::fprintf(stderr, "%s: --timeout-ms must be 1..3600000\n", argv[0]);
                return false;
            }
            cfg.timeout_ms = x;
        } else if (a == "--mirror") {
            const char* v = need_value("--mirror");
            if (v == nullptr) return false;
            cfg.mirror_path = v;
        } else if (a == "--mirror-ms") {
            const char* v = need_value("--mirror-ms");
            if (v == nullptr || !parse_long(v, 10, 60000, x)) {
                std::fprintf(stderr, "%s: --mirror-ms must be 10..60000\n", argv[0]);
                return false;
            }
            cfg.mirror_ms = x;
        } else if (a == "--prio") {
            const char* v = need_value("--prio");
            if (v == nullptr || !parse_long(v, 0, 255, x)) {
                std::fprintf(stderr, "%s: --prio must be 0..255\n", argv[0]);
                return false;
            }
            cfg.prio = static_cast<int>(x);
        } else if (a == "--once") {
            cfg.once = true;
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

extern "C" int io_read(resmgr_context_t* ctp, io_read_t* msg, RESMGR_OCB_T* ocb);
extern "C" int io_close_ocb(resmgr_context_t* ctp, void* reserved, RESMGR_OCB_T* ocb);

extern "C" int io_read(resmgr_context_t* ctp, io_read_t* msg, RESMGR_OCB_T* ocb) {
    int status = EOK;
    if ((status = iofunc_read_verify(ctp, msg, ocb, nullptr)) != EOK) {
        return status;
    }
    if ((msg->i.xtype & _IO_XTYPE_MASK) != _IO_XTYPE_NONE) {
        return ENOSYS;
    }

    // Fresh snapshot (with live staleness evaluation) at the start of each
    // read pass; later chunks of the same open reuse it so it is never torn.
    auto it = g_snapshots.find(ocb);
    if (it == g_snapshots.end()) {
        it = g_snapshots.emplace(ocb, current_json()).first;
    } else if (ocb->offset == 0) {
        it->second = current_json();
    }
    const std::string& snap = it->second;
    const std::size_t nbytes_total = snap.size();
    ocb->attr->nbytes = static_cast<off_t>(nbytes_total);

    const std::size_t off = static_cast<std::size_t>(ocb->offset);
    const std::size_t nleft = (off < nbytes_total) ? (nbytes_total - off) : 0;
    const std::size_t requested = static_cast<std::size_t>(_IO_READ_GET_NBYTES(msg));
    const std::size_t nbytes = (requested < nleft) ? requested : nleft;

    if (nbytes > 0) {
        ocb->offset += static_cast<off_t>(nbytes);
    }
    if (msg->i.nbytes > 0) {
        ocb->attr->flags |= IOFUNC_ATTR_ATIME;
    }

    MsgReply(ctp->rcvid, static_cast<long>(nbytes),
             nbytes > 0 ? const_cast<char*>(snap.data() + off) : nullptr, nbytes);
    return _RESMGR_NOREPLY;
}

extern "C" int io_close_ocb(resmgr_context_t* ctp, void* reserved, RESMGR_OCB_T* ocb) {
    g_snapshots.erase(ocb);
    return iofunc_close_ocb_default(ctp, reserved, ocb);
}

int main(int argc, char** argv) {
    signal(SIGPIPE, SIG_IGN);

    if (!parse_args(argc, argv, g_cfg)) {
        usage(argv[0]);
        return EXIT_FAILURE;
    }

    starpulse::rt::init_pi_mutex(&g_mutex);
    g_udp_fd = open_udp(g_cfg.port);
    if (g_udp_fd < 0) {
        return EXIT_FAILURE;
    }

    if (g_cfg.once) {
        const std::uint64_t deadline = mono_ns() + static_cast<std::uint64_t>(g_cfg.timeout_ms) * 1000000ULL;
        bool got = false;
        for (;;) {
            const std::uint64_t now = mono_ns();
            if (now >= deadline) break;
            const int left_ms = static_cast<int>((deadline - now) / 1000000ULL) + 1;
            if (receive_one(g_udp_fd, left_ms)) {
                got = true;
                break;
            }
        }
        std::fputs(current_json().c_str(), stdout);
        std::fputc('\n', stdout);
        return got ? EXIT_SUCCESS : EXIT_FAILURE;
    }

    pthread_t udp{};
    int prc = starpulse::rt::create_thread(&udp, "veh_udp_ingest", udp_main, nullptr, SCHED_FIFO,
                                           g_cfg.prio, false, "vehicle_rm");
    if (prc != EOK) {
        std::fprintf(stderr, "%s: pthread_create(udp) failed: %s\n", argv[0], std::strerror(prc));
        return EXIT_FAILURE;
    }
    if (!g_cfg.mirror_path.empty()) {
        pthread_t mirror{};
        // Background band: default scheduling, created by the default-priority main thread.
        prc = starpulse::rt::create_thread(&mirror, "veh_mirror", mirror_main, nullptr, SCHED_OTHER,
                                           0, false, "vehicle_rm");
        if (prc != EOK) {
            std::fprintf(stderr, "%s: pthread_create(mirror) failed: %s\n", argv[0],
                         std::strerror(prc));
            return EXIT_FAILURE;
        }
    }

    // No _NTO_CHF_FIXED_PRIORITY: the dispatch thread inherits each reader's priority.
    dispatch_t* dpp = dispatch_create();
    resmgr_attr_t rattr{};
    rattr.nparts_max = 1;
    rattr.msg_max_size = 2048;

    iofunc_func_init(_RESMGR_CONNECT_NFUNCS, &g_connect_funcs, _RESMGR_IO_NFUNCS, &g_io_funcs);
    g_io_funcs.read = io_read;
    g_io_funcs.read64 = io_read;
    g_io_funcs.close_ocb = io_close_ocb;

    iofunc_attr_init(&g_attr, S_IFNAM | 0666, nullptr, nullptr);
    g_attr.nbytes = 0;

    const int id = (dpp == nullptr) ? -1
                                    : resmgr_attach(dpp, &rattr, "/dev/vehicle", _FTYPE_ANY, 0,
                                                    &g_connect_funcs, &g_io_funcs, &g_attr);
    dispatch_context_t* ctp = (id == -1) ? nullptr : dispatch_context_alloc(dpp);
    if (ctp == nullptr) {
        std::fprintf(stderr, "%s: could not mount /dev/vehicle (%s). Run as root on QNX 8.0.\n",
                     argv[0], std::strerror(errno));
        if (g_cfg.mirror_path.empty()) {
            return EXIT_FAILURE;
        }
        std::printf("vehicle_rm: UDP 0.0.0.0:%u -> mirror %s only (no /dev/vehicle)\n",
                    static_cast<unsigned>(g_cfg.port), g_cfg.mirror_path.c_str());
        std::fflush(stdout);
        pthread_join(udp, nullptr);
        return EXIT_FAILURE;
    }

    std::printf("vehicle_rm: mounted /dev/vehicle, listening for Pixel 10 UDP on 0.0.0.0:%u "
                "(dispatch thread %s, priority inherited from each reader)\n",
                static_cast<unsigned>(g_cfg.port),
                starpulse::rt::describe(starpulse::rt::self_sched()).c_str());
    std::fflush(stdout);

    for (;;) {
        ctp = dispatch_block(ctp);
        if (ctp == nullptr) {
            std::fprintf(stderr, "%s: dispatch_block() failed: %s\n", argv[0], std::strerror(errno));
            return EXIT_FAILURE;
        }
        dispatch_handler(ctp);
    }
}
