#ifndef _QNX_SOURCE
#define _QNX_SOURCE
#endif
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

// starlink_rm — QNX 8.0 resource manager mounting /dev/starlink
//
// A poller thread calls the Starlink dish local gRPC API
// (SpaceX.API.Device.Device/Handle, get_status) over a zero-dependency
// HTTP/2 + protobuf client (starlink_grpc.cpp) and publishes each decoded
// DishGetStatusResponse as JSON. If the dish is unreachable or a poll fails,
// /dev/starlink reports {"connected":false,"status":"awaiting_live_dish",...}
// — never synthetic latency, throughput, SNR, or obstruction numbers.
//
// Usage:
//   starlink_rm [--host <ip>] [--port <port>] [--interval-ms <ms>] [--once]
//     --host         dish address (default 127.0.0.1, e.g. via ssh -R tunnel;
//                    use 192.168.100.1 when the VM can route to the dish)
//     --port         dish gRPC port (default 9200)
//     --interval-ms  poll period for /dev/starlink (default 500)
//     --once         poll once, print JSON to stdout, exit 0 if live else 1
//                    (does not mount /dev/starlink, no root needed)

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <string>

#include <pthread.h>
#include <signal.h>
#include <time.h>
#include <unistd.h>
#include <sys/stat.h>
#include <sys/iofunc.h>
#include <sys/dispatch.h>
#include <sys/neutrino.h>

#include "ipc_protocol.hpp"
#include "starlink_grpc.hpp"

namespace {

namespace sl = starpulse::starlink;

struct Config {
    std::string host = "127.0.0.1";
    std::uint16_t port = 9200;
    long interval_ms = 500;
    bool once = false;
    std::string target() const { return host + ":" + std::to_string(port); }
};

constexpr int kPollTimeoutMs = 2000;

Config g_cfg;

// Latest JSON document. Written by the poller thread, copied by io_read.
pthread_mutex_t g_json_mutex = PTHREAD_MUTEX_INITIALIZER;
std::string g_json;

// Per-open snapshot so a multi-chunk read of one open() always sees one
// consistent document, even if the poller publishes mid-read. Only touched
// from the (single) dispatch thread, so it needs no lock of its own.
std::map<const iofunc_ocb_t*, std::string> g_snapshots;

resmgr_connect_funcs_t g_connect_funcs{};
resmgr_io_funcs_t g_io_funcs{};
iofunc_attr_t g_attr{};

std::string current_json_copy() {
    pthread_mutex_lock(&g_json_mutex);
    std::string copy = g_json;
    pthread_mutex_unlock(&g_json_mutex);
    return copy;
}

void publish_json(std::string json) {
    pthread_mutex_lock(&g_json_mutex);
    g_json.swap(json);
    pthread_mutex_unlock(&g_json_mutex);
}

void timespec_add_ms(timespec& ts, long ms) {
    ts.tv_sec += ms / 1000;
    ts.tv_nsec += (ms % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) {
        ts.tv_sec += 1;
        ts.tv_nsec -= 1000000000L;
    }
}

void* poller_main(void*) {
    const std::string target = g_cfg.target();
    bool was_live = false;
    bool first = true;
    std::string last_err;

    timespec next{};
    clock_gettime(CLOCK_MONOTONIC, &next);
    for (;;) {
        sl::DishTelemetry t;
        std::string err;
        if (sl::poll_dish_status(g_cfg.host, g_cfg.port, kPollTimeoutMs, t, err)) {
            publish_json(sl::telemetry_to_json(t, target));
            if (!was_live || first) {
                std::fprintf(stderr, "starlink_rm: LIVE dish %s (%s, sw %s) at %s, poll %llu us\n",
                             t.device_id.c_str(), t.hardware_version.c_str(),
                             t.software_version.c_str(), target.c_str(),
                             static_cast<unsigned long long>(t.poll_latency_us));
            }
            was_live = true;
            last_err.clear();
        } else {
            publish_json(sl::disconnected_json(target));
            if (was_live || first || err != last_err) {
                std::fprintf(stderr, "starlink_rm: awaiting live dish at %s: %s\n",
                             target.c_str(), err.c_str());
            }
            was_live = false;
            last_err = err;
        }
        first = false;

        timespec_add_ms(next, g_cfg.interval_ms);
        timespec now{};
        clock_gettime(CLOCK_MONOTONIC, &now);
        if (now.tv_sec > next.tv_sec ||
            (now.tv_sec == next.tv_sec && now.tv_nsec > next.tv_nsec)) {
            next = now;  // a slow/failed poll overran the period; don't burst
            continue;
        }
        while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &next, nullptr) == EINTR) {
        }
    }
    return nullptr;
}

void usage(const char* argv0) {
    std::fprintf(stderr,
                 "usage: %s [--host <ip>] [--port <port>] [--interval-ms <ms>] [--once]\n"
                 "  --host         Starlink dish address (default 127.0.0.1)\n"
                 "  --port         dish gRPC port (default 9200)\n"
                 "  --interval-ms  poll period in ms (default 500)\n"
                 "  --once         poll once, print JSON, exit 0 if live else 1\n",
                 argv0);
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
        if (a == "--host") {
            const char* v = need_value("--host");
            if (v == nullptr) return false;
            cfg.host = v;
        } else if (a == "--port") {
            const char* v = need_value("--port");
            if (v == nullptr) return false;
            const long p = std::strtol(v, nullptr, 10);
            if (p <= 0 || p > 65535) {
                std::fprintf(stderr, "%s: bad --port %s\n", argv[0], v);
                return false;
            }
            cfg.port = static_cast<std::uint16_t>(p);
        } else if (a == "--interval-ms") {
            const char* v = need_value("--interval-ms");
            if (v == nullptr) return false;
            const long ms = std::strtol(v, nullptr, 10);
            if (ms < 50 || ms > 3600000) {
                std::fprintf(stderr, "%s: --interval-ms must be 50..3600000\n", argv[0]);
                return false;
            }
            cfg.interval_ms = ms;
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

    // Fresh snapshot at the start of each read pass; reuse it for the
    // remaining chunks of this open so the document is never torn.
    auto it = g_snapshots.find(ocb);
    if (it == g_snapshots.end()) {
        it = g_snapshots.emplace(ocb, current_json_copy()).first;
    } else if (ocb->offset == 0) {
        it->second = current_json_copy();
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

    // Reply directly from the stable per-OCB snapshot; nothing is left
    // pointing at memory the poller can replace after we return.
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

    if (g_cfg.once) {
        sl::DishTelemetry t;
        std::string err;
        if (sl::poll_dish_status(g_cfg.host, g_cfg.port, kPollTimeoutMs, t, err)) {
            std::fputs(sl::telemetry_to_json(t, g_cfg.target()).c_str(), stdout);
            return EXIT_SUCCESS;
        }
        std::fprintf(stderr, "starlink_rm: poll %s failed: %s\n", g_cfg.target().c_str(),
                     err.c_str());
        std::fputs(sl::disconnected_json(g_cfg.target()).c_str(), stdout);
        return EXIT_FAILURE;
    }

    publish_json(sl::disconnected_json(g_cfg.target()));

    dispatch_t* dpp = dispatch_create();
    if (dpp == nullptr) {
        std::fprintf(stderr, "%s: dispatch_create() failed\n", argv[0]);
        return EXIT_FAILURE;
    }

    resmgr_attr_t rattr{};
    rattr.nparts_max = 1;
    rattr.msg_max_size = 2048;

    iofunc_func_init(_RESMGR_CONNECT_NFUNCS, &g_connect_funcs,
                     _RESMGR_IO_NFUNCS, &g_io_funcs);
    g_io_funcs.read = io_read;
    g_io_funcs.read64 = io_read;
    g_io_funcs.close_ocb = io_close_ocb;

    iofunc_attr_init(&g_attr, S_IFNAM | 0666, nullptr, nullptr);
    g_attr.nbytes = 0;

    const int id = resmgr_attach(dpp, &rattr, "/dev/starlink", _FTYPE_ANY, 0,
                                 &g_connect_funcs, &g_io_funcs, &g_attr);
    if (id == -1) {
        std::fprintf(stderr,
                     "%s: resmgr_attach(\"/dev/starlink\") failed: %s\n"
                     "    Run as root on the QNX 8.0 target.\n",
                     argv[0], std::strerror(errno));
        return EXIT_FAILURE;
    }

    dispatch_context_t* ctp = dispatch_context_alloc(dpp);
    if (ctp == nullptr) {
        std::fprintf(stderr, "%s: dispatch_context_alloc() failed\n", argv[0]);
        return EXIT_FAILURE;
    }

    pthread_t poller{};
    const int prc = pthread_create(&poller, nullptr, poller_main, nullptr);
    if (prc != EOK) {
        std::fprintf(stderr, "%s: pthread_create(poller) failed: %s\n", argv[0],
                     std::strerror(prc));
        return EXIT_FAILURE;
    }

    std::printf("starlink_rm: mounted /dev/starlink, polling %s every %ld ms\n",
                g_cfg.target().c_str(), g_cfg.interval_ms);
    std::fflush(stdout);

    for (;;) {
        ctp = dispatch_block(ctp);
        if (ctp == nullptr) {
            std::fprintf(stderr, "%s: dispatch_block() failed: %s\n", argv[0],
                         std::strerror(errno));
            return EXIT_FAILURE;
        }
        dispatch_handler(ctp);
    }
}
