#ifndef _QNX_SOURCE
#define _QNX_SOURCE
#endif
#ifndef _POSIX_C_SOURCE
#define _POSIX_C_SOURCE 200809L
#endif

// starlink_grpc.cpp — HTTP/2 (h2c) + gRPC + protobuf client for the Starlink
// dish local API, written against POSIX sockets only (QNX 8.0 io-sock,
// link with -lsocket). See starlink_grpc.hpp for the verified field map.

#include "starlink_grpc.hpp"
#include "proto_wire.hpp"

#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <ctime>

#include <arpa/inet.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/types.h>
#include <unistd.h>

namespace starpulse {
namespace starlink {

namespace {

using proto::Field;
using proto::Reader;

// ------------------------------------------------------------ field numbers
constexpr std::uint32_t kRequestGetStatus = 1004;
constexpr std::uint32_t kResponseDishGetStatus = 2004;

constexpr const char kGrpcPath[] = "/SpaceX.API.Device.Device/Handle";

// ------------------------------------------------------------ HTTP/2 consts
enum FrameType : std::uint8_t {
    kData = 0x0,
    kHeaders = 0x1,
    kPriority = 0x2,
    kRstStream = 0x3,
    kSettings = 0x4,
    kPushPromise = 0x5,
    kPing = 0x6,
    kGoaway = 0x7,
    kWindowUpdate = 0x8,
    kContinuation = 0x9,
};
constexpr std::uint8_t kFlagEndStream = 0x1;
constexpr std::uint8_t kFlagAck = 0x1;
constexpr std::uint8_t kFlagEndHeaders = 0x4;
constexpr std::uint8_t kFlagPadded = 0x8;
constexpr std::uint32_t kStreamId = 1;
constexpr std::uint32_t kMaxFrameLen = 1U << 20;      // sanity cap
constexpr std::size_t kMaxResponseBytes = 4U << 20;   // sanity cap

std::uint64_t mono_us() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<std::uint64_t>(ts.tv_sec) * 1000000ULL +
           static_cast<std::uint64_t>(ts.tv_nsec) / 1000ULL;
}

std::int64_t realtime_ms() {
    timespec ts{};
    clock_gettime(CLOCK_REALTIME, &ts);
    return static_cast<std::int64_t>(ts.tv_sec) * 1000LL +
           static_cast<std::int64_t>(ts.tv_nsec) / 1000000LL;
}

// ------------------------------------------------------------ HTTP/2 framing
void append_frame(std::string& out, FrameType type, std::uint8_t flags, std::uint32_t stream,
                  const std::string& payload) {
    const std::uint32_t len = static_cast<std::uint32_t>(payload.size());
    out.push_back(static_cast<char>((len >> 16) & 0xFFU));
    out.push_back(static_cast<char>((len >> 8) & 0xFFU));
    out.push_back(static_cast<char>(len & 0xFFU));
    out.push_back(static_cast<char>(type));
    out.push_back(static_cast<char>(flags));
    out.push_back(static_cast<char>((stream >> 24) & 0x7FU));
    out.push_back(static_cast<char>((stream >> 16) & 0xFFU));
    out.push_back(static_cast<char>((stream >> 8) & 0xFFU));
    out.push_back(static_cast<char>(stream & 0xFFU));
    out.append(payload);
}

std::string be32(std::uint32_t v) {
    std::string s(4, '\0');
    s[0] = static_cast<char>((v >> 24) & 0xFFU);
    s[1] = static_cast<char>((v >> 16) & 0xFFU);
    s[2] = static_cast<char>((v >> 8) & 0xFFU);
    s[3] = static_cast<char>(v & 0xFFU);
    return s;
}

// ------------------------------------------------------------ HPACK (RFC 7541)
// Encoder only; no Huffman, no dynamic table. Static-table indices (Appendix A):
//   1 :authority   2 :method GET   3 :method POST   4 :path /
//   6 :scheme http   31 content-type
void hpack_int(std::string& out, std::uint8_t first_byte_bits, int prefix_bits,
               std::uint64_t value) {
    const std::uint64_t max_prefix = (1ULL << prefix_bits) - 1ULL;
    if (value < max_prefix) {
        out.push_back(static_cast<char>(first_byte_bits | static_cast<std::uint8_t>(value)));
        return;
    }
    out.push_back(static_cast<char>(first_byte_bits | static_cast<std::uint8_t>(max_prefix)));
    value -= max_prefix;
    while (value >= 0x80U) {
        out.push_back(static_cast<char>((value & 0x7FU) | 0x80U));
        value >>= 7;
    }
    out.push_back(static_cast<char>(value));
}

void hpack_string(std::string& out, const std::string& s) {
    hpack_int(out, 0x00, 7, s.size());  // H bit = 0 (raw octets)
    out.append(s);
}

// 6.2.2 Literal Header Field without Indexing — indexed name.
void hpack_literal_indexed_name(std::string& out, std::uint32_t name_index,
                                const std::string& value) {
    hpack_int(out, 0x00, 4, name_index);
    hpack_string(out, value);
}

// 6.2.2 Literal Header Field without Indexing — new name.
void hpack_literal_new_name(std::string& out, const std::string& name, const std::string& value) {
    out.push_back(static_cast<char>(0x00));
    hpack_string(out, name);
    hpack_string(out, value);
}

std::string build_header_block(const std::string& authority) {
    std::string hb;
    hpack_int(hb, 0x80, 7, 3);                         // :method: POST (indexed)
    hpack_int(hb, 0x80, 7, 6);                         // :scheme: http (indexed)
    hpack_literal_indexed_name(hb, 4, kGrpcPath);      // :path
    hpack_literal_indexed_name(hb, 1, authority);      // :authority
    hpack_literal_indexed_name(hb, 31, "application/grpc");  // content-type
    hpack_literal_new_name(hb, "te", "trailers");
    return hb;
}

// ------------------------------------------------------------ socket helpers
class Socket {
public:
    Socket() = default;
    ~Socket() {
        if (fd_ >= 0) {
            ::close(fd_);
        }
    }
    Socket(const Socket&) = delete;
    Socket& operator=(const Socket&) = delete;
    int fd() const noexcept { return fd_; }
    void reset(int fd) noexcept {
        if (fd_ >= 0) {
            ::close(fd_);
        }
        fd_ = fd;
    }

private:
    int fd_ = -1;
};

int send_flags() {
#ifdef MSG_NOSIGNAL
    return MSG_NOSIGNAL;
#else
    return 0;
#endif
}

bool send_all(int fd, const std::string& buf, std::string& err) {
    std::size_t off = 0;
    while (off < buf.size()) {
        const ssize_t n = ::send(fd, buf.data() + off, buf.size() - off, send_flags());
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            err = std::string("send: ") + std::strerror(errno);
            return false;
        }
        off += static_cast<std::size_t>(n);
    }
    return true;
}

// Returns 1 on success, 0 on clean EOF before any byte, -1 on error.
int recv_exact(int fd, std::uint8_t* buf, std::size_t len, std::uint64_t deadline_us,
               std::string& err) {
    std::size_t off = 0;
    while (off < len) {
        if (mono_us() > deadline_us) {
            err = "read deadline exceeded";
            return -1;
        }
        const ssize_t n = ::recv(fd, buf + off, len - off, 0);
        if (n == 0) {
            if (off == 0) {
                return 0;
            }
            err = "connection closed mid-frame";
            return -1;
        }
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                err = "read timeout";
            } else {
                err = std::string("recv: ") + std::strerror(errno);
            }
            return -1;
        }
        off += static_cast<std::size_t>(n);
    }
    return 1;
}

bool connect_with_timeout(const std::string& host, std::uint16_t port, int timeout_ms,
                          Socket& sock, std::string& err) {
    addrinfo hints{};
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    hints.ai_protocol = IPPROTO_TCP;
    addrinfo* res = nullptr;
    char port_str[8];
    std::snprintf(port_str, sizeof(port_str), "%u", static_cast<unsigned>(port));
    const int gai = ::getaddrinfo(host.c_str(), port_str, &hints, &res);
    if (gai != 0 || res == nullptr) {
        err = std::string("getaddrinfo(") + host + "): " + gai_strerror(gai);
        return false;
    }

    bool connected = false;
    for (addrinfo* ai = res; ai != nullptr && !connected; ai = ai->ai_next) {
        const int fd = ::socket(ai->ai_family, ai->ai_socktype, ai->ai_protocol);
        if (fd < 0) {
            err = std::string("socket: ") + std::strerror(errno);
            continue;
        }
        sock.reset(fd);

        const int fl = ::fcntl(fd, F_GETFL, 0);
        ::fcntl(fd, F_SETFL, fl | O_NONBLOCK);
        int rc = ::connect(fd, ai->ai_addr, ai->ai_addrlen);
        if (rc != 0 && errno == EINPROGRESS) {
            pollfd pfd{};
            pfd.fd = fd;
            pfd.events = POLLOUT;
            rc = ::poll(&pfd, 1, timeout_ms);
            if (rc == 0) {
                err = "connect timeout";
                continue;
            }
            if (rc < 0) {
                err = std::string("poll: ") + std::strerror(errno);
                continue;
            }
            int so_err = 0;
            socklen_t so_len = sizeof(so_err);
            ::getsockopt(fd, SOL_SOCKET, SO_ERROR, &so_err, &so_len);
            if (so_err != 0) {
                err = std::string("connect: ") + std::strerror(so_err);
                continue;
            }
        } else if (rc != 0) {
            err = std::string("connect: ") + std::strerror(errno);
            continue;
        }
        ::fcntl(fd, F_SETFL, fl & ~O_NONBLOCK);

        timeval tv{};
        tv.tv_sec = timeout_ms / 1000;
        tv.tv_usec = static_cast<decltype(tv.tv_usec)>((timeout_ms % 1000) * 1000);
        ::setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        ::setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
        int one = 1;
        ::setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
#ifdef SO_NOSIGPIPE
        ::setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
#endif
        connected = true;
    }
    ::freeaddrinfo(res);
    return connected;
}

// ------------------------------------------------------------ protobuf decode
const char* const kAlertNames[] = {
    nullptr,                          // 0
    "motors_stuck",                   // 1
    "thermal_shutdown",               // 2
    "thermal_throttle",               // 3
    "unexpected_location",            // 4
    "mast_not_near_vertical",         // 5
    "slow_ethernet_speeds",           // 6
    nullptr,                          // 7 reserved
    "install_pending",                // 8
    "is_heating",                     // 9
    "power_supply_thermal_throttle",  // 10
    "is_power_save_idle",             // 11
    nullptr,                          // 12 reserved
    nullptr,                          // 13 reserved
    "dbf_telem_stale",                // 14
    nullptr,                          // 15 reserved
    "low_motor_current",              // 16
    "lower_signal_than_predicted",    // 17
    "slow_ethernet_speeds_100",       // 18
    "obstruction_map_reset",          // 19
    "dish_water_detected",            // 20
    "router_water_detected",          // 21
    "upsu_router_port_slow",          // 22
    "no_ethernet_link",               // 23
};

const char* outage_cause_name(std::int32_t c) {
    switch (c) {
        case 0: return "UNKNOWN";
        case 1: return "BOOTING";
        case 2: return "STOWED";
        case 3: return "THERMAL_SHUTDOWN";
        case 4: return "NO_SCHEDULE";
        case 5: return "NO_SATS";
        case 6: return "OBSTRUCTED";
        case 7: return "NO_DOWNLINK";
        case 8: return "NO_PINGS";
        case 9: return "ACTUATOR_ACTIVITY";
        case 10: return "CABLE_TEST";
        case 11: return "SLEEPING";
        case 13: return "SKY_SEARCH";
        case 14: return "INHIBIT_RF";
        default: return nullptr;
    }
}

const char* mobility_class_name(std::int32_t v) {
    switch (v) {
        case 0: return "STATIONARY";
        case 1: return "NOMADIC";
        case 2: return "MOBILE";
        default: return nullptr;
    }
}

const char* class_of_service_name(std::int32_t v) {
    switch (v) {
        case 0: return "UNKNOWN_USER_CLASS_OF_SERVICE";
        case 1: return "CONSUMER";
        case 2: return "BUSINESS";
        case 3: return "BUSINESS_PLUS";
        case 4: return "COMMERCIAL_AVIATION";
        default: return nullptr;
    }
}

const char* sw_update_state_name(std::int32_t v) {
    switch (v) {
        case 0: return "SOFTWARE_UPDATE_STATE_UNKNOWN";
        case 1: return "IDLE";
        case 2: return "FETCHING";
        case 3: return "PRE_CHECK";
        case 4: return "WRITING";
        case 5: return "POST_CHECK";
        case 6: return "REBOOT_REQUIRED";
        case 7: return "DISABLED";
        case 8: return "FAULTED";
        default: return nullptr;
    }
}

bool decode_device_info(const Field& msg, DishTelemetry& t) {
    Reader r(msg);
    Field f;
    while (r.next(f)) {
        if (f.type != proto::kLen) {
            continue;
        }
        switch (f.number) {
            case 1: t.device_id = f.as_string(); break;
            case 2: t.hardware_version = f.as_string(); break;
            case 3: t.software_version = f.as_string(); break;
            default: break;
        }
    }
    return r.ok();
}

bool decode_device_state(const Field& msg, DishTelemetry& t) {
    Reader r(msg);
    Field f;
    t.has_device_state = true;
    while (r.next(f)) {
        if (f.number == 1 && f.type == proto::kVarint) {
            t.uptime_s = f.u64;
        }
    }
    return r.ok();
}

bool decode_obstruction(const Field& msg, DishObstruction& o) {
    Reader r(msg);
    Field f;
    o.present = true;
    while (r.next(f)) {
        const bool i32 = f.type == proto::kI32;
        const bool vi = f.type == proto::kVarint;
        switch (f.number) {
            case 1: if (i32) o.fraction_obstructed = f.as_float(); break;
            case 2: Reader::append_floats(f, o.wedge_fraction_obstructed); break;
            case 3: Reader::append_floats(f, o.wedge_abs_fraction_obstructed); break;
            case 4: if (i32) o.valid_s = f.as_float(); break;
            case 5: if (vi) o.currently_obstructed = f.as_bool(); break;
            case 6: if (i32) o.avg_prolonged_obstruction_duration_s = f.as_float(); break;
            case 7: if (i32) o.avg_prolonged_obstruction_interval_s = f.as_float(); break;
            case 8: if (vi) o.avg_prolonged_obstruction_valid = f.as_bool(); break;
            case 9: if (i32) o.time_obstructed = f.as_float(); break;
            case 10: if (vi) o.patches_valid = static_cast<std::uint32_t>(f.u64); break;
            case 11: if (vi) o.map_valid = f.as_bool(); break;
            default: break;
        }
    }
    return r.ok();
}

bool decode_outage(const Field& msg, DishOutageInfo& o) {
    Reader r(msg);
    Field f;
    o.present = true;
    while (r.next(f)) {
        if (f.type != proto::kVarint) {
            continue;
        }
        switch (f.number) {
            case 1: o.cause = f.as_int32(); break;
            case 2: o.start_timestamp_ns = f.as_int64(); break;
            case 3: o.duration_ns = f.u64; break;
            case 4: o.did_switch = f.as_bool(); break;
            default: break;
        }
    }
    return r.ok();
}

bool decode_gps(const Field& msg, DishTelemetry& t) {
    Reader r(msg);
    Field f;
    t.has_gps = true;
    while (r.next(f)) {
        if (f.type != proto::kVarint) {
            continue;
        }
        if (f.number == 1) {
            t.gps_valid = f.as_bool();
        } else if (f.number == 2) {
            t.gps_sats = static_cast<std::uint32_t>(f.u64);
        }
    }
    return r.ok();
}

bool decode_alerts(const Field& msg, DishTelemetry& t) {
    Reader r(msg);
    Field f;
    while (r.next(f)) {
        if (f.type != proto::kVarint || !f.as_bool()) {
            continue;
        }
        const std::size_t n = sizeof(kAlertNames) / sizeof(kAlertNames[0]);
        if (f.number < n && kAlertNames[f.number] != nullptr) {
            t.active_alerts.emplace_back(kAlertNames[f.number]);
        } else {
            t.active_alerts.emplace_back("alert_field_" + std::to_string(f.number));
        }
    }
    return r.ok();
}

bool decode_dish_get_status(const Field& msg, DishTelemetry& t) {
    Reader r(msg);
    Field f;
    bool ok = true;
    while (r.next(f)) {
        const bool i32 = f.type == proto::kI32;
        const bool vi = f.type == proto::kVarint;
        const bool len = f.type == proto::kLen;
        switch (f.number) {
            case 1: if (len) ok = decode_device_info(f, t) && ok; break;
            case 2: if (len) ok = decode_device_state(f, t) && ok; break;
            case 1002: if (i32) t.seconds_to_first_nonempty_slot = f.as_float(); break;
            case 1003: if (i32) t.pop_ping_drop_rate = f.as_float(); break;
            case 1004: if (len) ok = decode_obstruction(f, t.obstruction) && ok; break;
            case 1005: if (len) ok = decode_alerts(f, t) && ok; break;
            case 1007: if (i32) t.downlink_throughput_bps = f.as_float(); break;
            case 1008: if (i32) t.uplink_throughput_bps = f.as_float(); break;
            case 1009: if (i32) t.pop_ping_latency_ms = f.as_float(); break;
            case 1010: if (vi) t.stow_requested = f.as_bool(); break;
            case 1011: if (i32) t.boresight_azimuth_deg = f.as_float(); break;
            case 1012: if (i32) t.boresight_elevation_deg = f.as_float(); break;
            case 1014: if (len) ok = decode_outage(f, t.outage) && ok; break;
            case 1015: if (len) ok = decode_gps(f, t) && ok; break;
            case 1016: if (vi) t.eth_speed_mbps = f.as_int32(); break;
            case 1017: if (vi) t.mobility_class = f.as_int32(); break;
            case 1018: if (vi) t.is_snr_above_noise_floor = f.as_bool(); break;
            case 1020: if (vi) t.class_of_service = f.as_int32(); break;
            case 1021: if (vi) t.software_update_state = f.as_int32(); break;
            case 1022: if (vi) t.is_snr_persistently_low = f.as_bool(); break;
            default: break;  // unknown/newer fields skipped
        }
    }
    return ok && r.ok();
}

// ------------------------------------------------------------ JSON helpers
void json_escape(std::string& out, const std::string& s) {
    out.push_back('"');
    for (const char ch : s) {
        const unsigned char c = static_cast<unsigned char>(ch);
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back(ch);
                }
        }
    }
    out.push_back('"');
}

class JsonObj {
public:
    explicit JsonObj(std::string& out) : out_(out) { out_.push_back('{'); }
    void key(const char* k) {
        if (!first_) {
            out_.push_back(',');
        }
        first_ = false;
        out_.push_back('"');
        out_ += k;
        out_ += "\":";
    }
    void str(const char* k, const std::string& v) { key(k); json_escape(out_, v); }
    void boolean(const char* k, bool v) { key(k); out_ += v ? "true" : "false"; }
    void u64(const char* k, std::uint64_t v) { key(k); out_ += std::to_string(v); }
    void i64(const char* k, std::int64_t v) { key(k); out_ += std::to_string(v); }
    void num(const char* k, double v) {
        key(k);
        if (!std::isfinite(v)) {
            out_ += "null";
            return;
        }
        char buf[40];
        std::snprintf(buf, sizeof(buf), "%.9g", v);
        out_ += buf;
    }
    void enum_name(const char* k, const char* name, std::int32_t raw) {
        key(k);
        if (name != nullptr) {
            json_escape(out_, name);
        } else {
            out_ += std::to_string(raw);
        }
    }
    void float_array(const char* k, const std::vector<float>& v) {
        key(k);
        out_.push_back('[');
        for (std::size_t i = 0; i < v.size(); ++i) {
            if (i != 0) {
                out_.push_back(',');
            }
            char buf[40];
            if (std::isfinite(v[i])) {
                std::snprintf(buf, sizeof(buf), "%.9g", static_cast<double>(v[i]));
            } else {
                std::snprintf(buf, sizeof(buf), "null");
            }
            out_ += buf;
        }
        out_.push_back(']');
    }
    std::string& raw() { return out_; }
    void close() { out_.push_back('}'); }

private:
    std::string& out_;
    bool first_ = true;
};

}  // namespace

// ============================================================ public API

std::string build_get_status_request() {
    std::string req;
    proto::put_len_field(req, kRequestGetStatus, std::string());  // get_status {}
    return req;
}

bool decode_response(const std::uint8_t* data, std::size_t size, DishTelemetry& out,
                     std::string& err) {
    Reader r(data, size);
    Field f;
    bool found = false;
    while (r.next(f)) {
        if (f.number == kResponseDishGetStatus && f.type == proto::kLen) {
            if (!decode_dish_get_status(f, out)) {
                err = "malformed DishGetStatusResponse";
                return false;
            }
            found = true;
        }
    }
    if (!r.ok()) {
        err = "malformed Response protobuf";
        return false;
    }
    if (!found) {
        err = "Response has no dish_get_status (is the target a Starlink dish?)";
        return false;
    }
    return true;
}

bool poll_dish_status(const std::string& host, std::uint16_t port, int timeout_ms,
                      DishTelemetry& out, std::string& err) {
    out = DishTelemetry{};
    const std::uint64_t t0 = mono_us();
    const std::uint64_t deadline = t0 + static_cast<std::uint64_t>(timeout_ms) * 3000ULL;

    Socket sock;
    if (!connect_with_timeout(host, port, timeout_ms, sock, err)) {
        return false;
    }
    const int fd = sock.fd();

    // --- client preface + SETTINGS + HEADERS + DATA in one write
    const std::string authority = host + ":" + std::to_string(port);
    const std::string pb = build_get_status_request();
    std::string grpc_msg;
    grpc_msg.push_back('\0');  // not compressed
    grpc_msg += be32(static_cast<std::uint32_t>(pb.size()));
    grpc_msg += pb;

    std::string wire = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n";
    append_frame(wire, kSettings, 0, 0, std::string());
    append_frame(wire, kHeaders, kFlagEndHeaders, kStreamId, build_header_block(authority));
    append_frame(wire, kData, kFlagEndStream, kStreamId, grpc_msg);
    if (!send_all(fd, wire, err)) {
        return false;
    }

    // --- frame loop
    std::string body;
    bool stream_done = false;
    std::uint8_t hdr[9];
    std::vector<std::uint8_t> payload;
    while (!stream_done) {
        const int rc = recv_exact(fd, hdr, sizeof(hdr), deadline, err);
        if (rc == 0) {
            break;  // EOF; judged below by whether a full gRPC message arrived
        }
        if (rc < 0) {
            return false;
        }
        const std::uint32_t len = (static_cast<std::uint32_t>(hdr[0]) << 16) |
                                  (static_cast<std::uint32_t>(hdr[1]) << 8) | hdr[2];
        const std::uint8_t type = hdr[3];
        const std::uint8_t flags = hdr[4];
        const std::uint32_t stream = ((static_cast<std::uint32_t>(hdr[5]) & 0x7FU) << 24) |
                                     (static_cast<std::uint32_t>(hdr[6]) << 16) |
                                     (static_cast<std::uint32_t>(hdr[7]) << 8) | hdr[8];
        if (len > kMaxFrameLen) {
            err = "HTTP/2 frame too large";
            return false;
        }
        payload.resize(len);
        if (len > 0 && recv_exact(fd, payload.data(), len, deadline, err) != 1) {
            if (err.empty()) {
                err = "connection closed mid-frame";
            }
            return false;
        }

        switch (type) {
            case kSettings:
                if ((flags & kFlagAck) == 0) {
                    std::string ack;
                    append_frame(ack, kSettings, kFlagAck, 0, std::string());
                    if (!send_all(fd, ack, err)) {
                        return false;
                    }
                }
                break;
            case kPing:
                if ((flags & kFlagAck) == 0 && len == 8) {
                    std::string pong;
                    append_frame(pong, kPing, kFlagAck, 0,
                                 std::string(reinterpret_cast<const char*>(payload.data()), 8));
                    if (!send_all(fd, pong, err)) {
                        return false;
                    }
                }
                break;
            case kData: {
                if (stream != kStreamId) {
                    break;
                }
                std::size_t start = 0;
                std::size_t end = len;
                if ((flags & kFlagPadded) != 0) {
                    if (len < 1 || payload[0] >= len) {
                        err = "bad DATA padding";
                        return false;
                    }
                    start = 1;
                    end = len - payload[0];
                }
                body.append(reinterpret_cast<const char*>(payload.data()) + start, end - start);
                if (body.size() > kMaxResponseBytes) {
                    err = "response too large";
                    return false;
                }
                if ((flags & kFlagEndStream) != 0) {
                    stream_done = true;
                } else if (len > 0) {
                    // Return flow-control credit for connection and stream.
                    std::string wu;
                    append_frame(wu, kWindowUpdate, 0, 0, be32(len));
                    append_frame(wu, kWindowUpdate, 0, kStreamId, be32(len));
                    if (!send_all(fd, wu, err)) {
                        return false;
                    }
                }
                break;
            }
            case kHeaders:
                // Response headers / trailers. Header values are not needed:
                // success is proven by a decodable DishGetStatusResponse.
                if (stream == kStreamId && (flags & kFlagEndStream) != 0) {
                    stream_done = true;
                }
                break;
            case kRstStream:
                if (stream == kStreamId) {
                    const std::uint32_t code =
                        len >= 4 ? ((static_cast<std::uint32_t>(payload[0]) << 24) |
                                    (static_cast<std::uint32_t>(payload[1]) << 16) |
                                    (static_cast<std::uint32_t>(payload[2]) << 8) | payload[3])
                                 : 0;
                    err = "RST_STREAM error code " + std::to_string(code);
                    return false;
                }
                break;
            case kGoaway:
                stream_done = true;  // evaluate whatever arrived
                break;
            case kWindowUpdate:
            case kPriority:
            case kContinuation:
            case kPushPromise:  // we never enabled push; ignore defensively
            default:
                break;
        }
    }

    // --- polite shutdown (best effort)
    {
        std::string ga;
        std::string goaway_payload = be32(kStreamId) + be32(0);  // last stream, NO_ERROR
        append_frame(ga, kGoaway, 0, 0, goaway_payload);
        std::string ignored;
        send_all(fd, ga, ignored);
    }

    // --- gRPC length-prefixed message
    if (body.size() < 5) {
        err = body.empty() ? "no gRPC response message (trailers-only / gRPC error)"
                           : "truncated gRPC frame header";
        return false;
    }
    const auto* b = reinterpret_cast<const std::uint8_t*>(body.data());
    if (b[0] != 0) {
        err = "compressed gRPC response not supported";
        return false;
    }
    const std::uint32_t mlen = (static_cast<std::uint32_t>(b[1]) << 24) |
                               (static_cast<std::uint32_t>(b[2]) << 16) |
                               (static_cast<std::uint32_t>(b[3]) << 8) | b[4];
    if (body.size() < 5ULL + mlen) {
        err = "truncated gRPC message";
        return false;
    }
    if (!decode_response(b + 5, mlen, out, err)) {
        return false;
    }
    out.poll_latency_us = mono_us() - t0;
    out.polled_at_unix_ms = realtime_ms();
    return true;
}

std::string telemetry_to_json(const DishTelemetry& t, const std::string& target) {
    std::string s;
    s.reserve(1536);
    JsonObj o(s);
    o.boolean("connected", true);
    o.str("status", "live");
    o.str("target", target);
    o.u64("poll_latency_us", t.poll_latency_us);
    o.i64("polled_at_unix_ms", t.polled_at_unix_ms);

    const char* state = "CONNECTED";
    std::string state_buf;
    if (t.outage.present) {
        if (t.outage.cause == 4) {
            state = "SEARCHING";  // NO_SCHEDULE, same mapping as starlink-grpc-tools
        } else if (const char* n = outage_cause_name(t.outage.cause)) {
            state = n;
        } else {
            state_buf = std::to_string(t.outage.cause);
            state = state_buf.c_str();
        }
    }
    o.str("state", state);

    o.str("device_id", t.device_id);
    o.str("hardware_version", t.hardware_version);
    o.str("software_version", t.software_version);
    if (t.has_device_state) {
        o.u64("uptime_s", t.uptime_s);
    }
    o.num("pop_ping_latency_ms", t.pop_ping_latency_ms);
    o.num("pop_ping_drop_rate", t.pop_ping_drop_rate);
    o.num("downlink_throughput_bps", t.downlink_throughput_bps);
    o.num("uplink_throughput_bps", t.uplink_throughput_bps);
    o.num("downlink_mbps", static_cast<double>(t.downlink_throughput_bps) / 1e6);
    o.num("uplink_mbps", static_cast<double>(t.uplink_throughput_bps) / 1e6);
    o.num("boresight_azimuth_deg", t.boresight_azimuth_deg);
    o.num("boresight_elevation_deg", t.boresight_elevation_deg);
    o.num("seconds_to_first_nonempty_slot", t.seconds_to_first_nonempty_slot);
    o.boolean("is_snr_above_noise_floor", t.is_snr_above_noise_floor);
    o.boolean("is_snr_persistently_low", t.is_snr_persistently_low);
    o.boolean("stow_requested", t.stow_requested);
    o.i64("eth_speed_mbps", t.eth_speed_mbps);
    o.enum_name("mobility_class", mobility_class_name(t.mobility_class), t.mobility_class);
    o.enum_name("class_of_service", class_of_service_name(t.class_of_service),
                t.class_of_service);
    o.enum_name("software_update_state", sw_update_state_name(t.software_update_state),
                t.software_update_state);

    if (t.obstruction.present) {
        const DishObstruction& ob = t.obstruction;
        o.key("obstruction");
        JsonObj oo(o.raw());
        oo.boolean("currently_obstructed", ob.currently_obstructed);
        oo.num("fraction_obstructed", ob.fraction_obstructed);
        oo.num("time_obstructed", ob.time_obstructed);
        oo.num("valid_s", ob.valid_s);
        oo.u64("patches_valid", ob.patches_valid);
        oo.boolean("map_valid", ob.map_valid);
        oo.boolean("avg_prolonged_obstruction_valid", ob.avg_prolonged_obstruction_valid);
        oo.num("avg_prolonged_obstruction_duration_s", ob.avg_prolonged_obstruction_duration_s);
        oo.num("avg_prolonged_obstruction_interval_s", ob.avg_prolonged_obstruction_interval_s);
        if (!ob.wedge_fraction_obstructed.empty()) {
            oo.float_array("wedge_fraction_obstructed", ob.wedge_fraction_obstructed);
        }
        if (!ob.wedge_abs_fraction_obstructed.empty()) {
            oo.float_array("wedge_abs_fraction_obstructed", ob.wedge_abs_fraction_obstructed);
        }
        oo.close();
    }

    if (t.outage.present) {
        o.key("outage");
        JsonObj oo(o.raw());
        oo.enum_name("cause", outage_cause_name(t.outage.cause), t.outage.cause);
        oo.i64("start_timestamp_ns", t.outage.start_timestamp_ns);
        oo.u64("duration_ns", t.outage.duration_ns);
        oo.boolean("did_switch", t.outage.did_switch);
        oo.close();
    }

    if (t.has_gps) {
        o.key("gps");
        JsonObj oo(o.raw());
        oo.boolean("gps_valid", t.gps_valid);
        oo.u64("gps_sats", t.gps_sats);
        oo.close();
    }

    o.key("alerts");
    s.push_back('[');
    for (std::size_t i = 0; i < t.active_alerts.size(); ++i) {
        if (i != 0) {
            s.push_back(',');
        }
        json_escape(s, t.active_alerts[i]);
    }
    s.push_back(']');
    o.close();
    s.push_back('\n');
    return s;
}

std::string disconnected_json(const std::string& target) {
    std::string s = "{\"connected\":false,\"status\":\"awaiting_live_dish\",\"target\":";
    json_escape(s, target);
    s += "}\n";
    return s;
}

}  // namespace starlink
}  // namespace starpulse
