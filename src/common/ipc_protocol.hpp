#pragma once

// Shared native QNX IPC definitions for StarPulse QNX.
// Custom message types live above _IO_MAX so they never collide with
// the resource-manager I/O protocol. Pulse codes start at _PULSE_CODE_MINAVAIL.
//
// Telemetry structs describe live Starlink Mini gRPC dish metrics and
// Pixel 10 GPS/IMU frames. They are filled only from real hardware (or
// a later replay of a real capture). There is no seed or synthetic data.

#include <array>
#include <cstdint>
#include <sys/iomsg.h>
#include <sys/neutrino.h>

namespace starpulse {
namespace ipc {

enum class MessageType : std::uint16_t {
    kGetStarlinkTelemetry = static_cast<std::uint16_t>(_IO_MAX + 1),
    kGetVehicleFrame      = static_cast<std::uint16_t>(_IO_MAX + 2),
    kBlackboxRecord       = static_cast<std::uint16_t>(_IO_MAX + 3),
    kBenchPing            = static_cast<std::uint16_t>(_IO_MAX + 4),
    kShutdown             = static_cast<std::uint16_t>(_IO_MAX + 5),
};

// Application pulse codes (QNX reserves values below _PULSE_CODE_MINAVAIL).
enum PulseCode : std::int8_t {
    kPulseObstruction = static_cast<std::int8_t>(_PULSE_CODE_MINAVAIL + 0),
    kPulseDropout     = static_cast<std::int8_t>(_PULSE_CODE_MINAVAIL + 1),
    kPulseHeartbeat   = static_cast<std::int8_t>(_PULSE_CODE_MINAVAIL + 2),
    kPulseVehicleFix  = static_cast<std::int8_t>(_PULSE_CODE_MINAVAIL + 3),
    // starlink_rm poller -> outage_monitor: a fresh dish sample was just
    // published to /dev/starlink. Pulse value = low 32 bits of the poller's
    // ClockCycles() at publish time, so the monitor can measure hand-off latency.
    kPulseDishSampleReady = static_cast<std::int8_t>(_PULSE_CODE_MINAVAIL + 4),
};

// outage_monitor registers its pulse channel under this name with
// name_attach(); starlink_rm finds it with name_open() (both optional).
constexpr const char kMonitorName[] = "starpulse_monitor";

// Optional pulse value bits for obstruction pulses (12-wedge sky map).
constexpr std::int32_t kPulseWedgeMask = 0x0FFF;

struct IpcHeader {
    MessageType type;
    std::uint16_t reserved;
    std::uint32_t payload_bytes;
};

// Live Starlink Mini dish diagnostics (populated by starlink_rm gRPC polling).
struct StarlinkDishTelemetry {
    std::uint64_t timestamp_ns;
    bool connected;
    bool obstructed;
    double ping_latency_ms;
    double packet_drop_rate_pct;
    double downlink_mbps;
    double uplink_mbps;
    double snr;
    double dish_tilt_deg;
    double boresight_error_deg;
    std::array<float, 12> wedge_obstruction;
};

// Live Pixel 10 GPS + IMU frame (populated by vehicle_rm).
struct VehicleImuFrame {
    std::uint64_t timestamp_ns;
    double latitude_deg;
    double longitude_deg;
    double altitude_m;
    double speed_mps;
    double heading_deg;
    double pitch_deg;
    double roll_deg;
    double accel_x_mps2;
    double accel_y_mps2;
    double accel_z_mps2;
};

// Day 1 jitter_bench IPC payload (timing only; not telemetry).
struct BenchPing {
    IpcHeader header;
    std::uint64_t client_cycles;
};

struct BenchPong {
    std::uint64_t client_cycles;
    std::uint64_t server_cycles;
};

}  // namespace ipc
}  // namespace starpulse
