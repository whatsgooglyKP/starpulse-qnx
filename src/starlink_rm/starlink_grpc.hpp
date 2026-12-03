#pragma once

// starlink_grpc.hpp — zero-dependency Starlink dish gRPC client (C++17).
//
// Speaks HTTP/2 cleartext (h2c, prior knowledge) + gRPC framing directly over
// a POSIX socket to call SpaceX.API.Device.Device/Handle with
// Request{get_status:{}} and decodes Response{dish_get_status:{...}}.
//
// Protobuf field numbers / scalar types are taken from the public
// spacex/api/device/{device,dish,common}.proto definitions as reflected from
// live dishes (github.com/clarkzjw/starlink-grpc-golang, mirrored by
// sparky8512/starlink-grpc-tools):
//
//   Request.get_status                        = 1004 (GetStatusRequest, LEN)
//   Response.dish_get_status                  = 2004 (DishGetStatusResponse, LEN)
//   DishGetStatusResponse
//     device_info 1 (msg)  device_state 2 (msg)  obstruction_stats 1004 (msg)
//     alerts 1005 (msg)    outage 1014 (msg)     gps_stats 1015 (msg)
//     seconds_to_first_nonempty_slot 1002 float  pop_ping_drop_rate 1003 float
//     downlink_throughput_bps 1007 float         uplink_throughput_bps 1008 float
//     pop_ping_latency_ms 1009 float             stow_requested 1010 bool
//     boresight_azimuth_deg 1011 float           boresight_elevation_deg 1012 float
//     eth_speed_mbps 1016 int32                  mobility_class 1017 enum
//     is_snr_above_noise_floor 1018 bool         class_of_service 1020 enum
//     software_update_state 1021 enum            is_snr_persistently_low 1022 bool
//   DeviceInfo   id 1, hardware_version 2, software_version 3 (string)
//   DeviceState  uptime_s 1 (uint64)
//   DishObstructionStats
//     fraction_obstructed 1 float  valid_s 4 float  currently_obstructed 5 bool
//     avg_prolonged_obstruction_duration_s 6 float
//     avg_prolonged_obstruction_interval_s 7 float
//     avg_prolonged_obstruction_valid 8 bool  time_obstructed 9 float
//     patches_valid 10 uint32  map_valid 11 bool
//     (legacy, now `reserved` in current firmware: wedge_fraction_obstructed 2,
//      wedge_abs_fraction_obstructed 3 — repeated float; decoded only if a
//      dish still sends them, otherwise omitted, never fabricated)
//   DishOutage   cause 1 enum, start_timestamp_ns 2 int64, duration_ns 3 uint64,
//                did_switch 4 bool
//   DishGpsStats gps_valid 1 bool, gps_sats 2 uint32
//   DishAlerts   bool flags 1..23 (see starlink_grpc.cpp)

#include <cstdint>
#include <string>
#include <vector>

namespace starpulse {
namespace starlink {

struct DishObstruction {
    bool present = false;
    bool currently_obstructed = false;
    float fraction_obstructed = 0.0F;
    float time_obstructed = 0.0F;
    float valid_s = 0.0F;
    std::uint32_t patches_valid = 0;
    bool map_valid = false;
    float avg_prolonged_obstruction_duration_s = 0.0F;
    float avg_prolonged_obstruction_interval_s = 0.0F;
    bool avg_prolonged_obstruction_valid = false;
    std::vector<float> wedge_fraction_obstructed;      // legacy field 2
    std::vector<float> wedge_abs_fraction_obstructed;  // legacy field 3
};

struct DishOutageInfo {
    bool present = false;
    std::int32_t cause = 0;
    std::int64_t start_timestamp_ns = 0;
    std::uint64_t duration_ns = 0;
    bool did_switch = false;
};

struct DishTelemetry {
    // DeviceInfo / DeviceState
    std::string device_id;
    std::string hardware_version;
    std::string software_version;
    bool has_device_state = false;
    std::uint64_t uptime_s = 0;

    // DishGetStatusResponse scalars
    float seconds_to_first_nonempty_slot = 0.0F;
    float pop_ping_drop_rate = 0.0F;
    float pop_ping_latency_ms = 0.0F;
    float downlink_throughput_bps = 0.0F;
    float uplink_throughput_bps = 0.0F;
    float boresight_azimuth_deg = 0.0F;
    float boresight_elevation_deg = 0.0F;
    bool stow_requested = false;
    std::int32_t eth_speed_mbps = 0;
    std::int32_t mobility_class = 0;
    std::int32_t class_of_service = 0;
    std::int32_t software_update_state = 0;
    bool is_snr_above_noise_floor = false;
    bool is_snr_persistently_low = false;

    DishObstruction obstruction;
    DishOutageInfo outage;

    bool has_gps = false;
    bool gps_valid = false;
    std::uint32_t gps_sats = 0;

    std::vector<std::string> active_alerts;

    // Measured by us, not by the dish.
    std::uint64_t poll_latency_us = 0;     // TCP connect -> last frame, CLOCK_MONOTONIC
    std::int64_t polled_at_unix_ms = 0;    // CLOCK_REALTIME at completion
};

// Builds the protobuf body for Request{get_status: GetStatusRequest{}}.
std::string build_get_status_request();

// Decodes a serialized SpaceX.API.Device.Response. Returns false (with err) if
// the bytes are malformed or carry no dish_get_status.
bool decode_response(const std::uint8_t* data, std::size_t size, DishTelemetry& out,
                     std::string& err);

// One full poll: TCP connect, HTTP/2 preface, unary gRPC Handle(get_status),
// decode. timeout_ms bounds connect and every socket read/write.
bool poll_dish_status(const std::string& host, std::uint16_t port, int timeout_ms,
                      DishTelemetry& out, std::string& err);

// JSON renderers (each ends with '\n').
std::string telemetry_to_json(const DishTelemetry& t, const std::string& target);
std::string disconnected_json(const std::string& target);

}  // namespace starlink
}  // namespace starpulse
