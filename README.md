# StarPulse QNX

Deterministic Software-Defined Vehicle black-box for the **QNX Global Hackathon 2026** — Automotive & Mobility track.

StarPulse QNX runs a C++17 microkernel stack on **QNX SDP 8.0** that fuses live **Starlink Mini** dish diagnostics with **Pixel 10** vehicle motion, logs a zero-loss ring buffer through dead zones, and measures real scheduling jitter in microseconds. No synthetic, mock, or seed telemetry — every number comes from live hardware or a later replay of a real capture.

## Architecture

```mermaid
flowchart LR
  Dish["Starlink Mini<br/>gRPC 192.168.100.1:9200"] --> SRM["starlink_rm<br/>/dev/starlink"]
  Pixel["Pixel 10 GPS / IMU"] --> VRM["vehicle_rm<br/>/dev/vehicle"]
  SRM -->|"MsgSend / Pulse"| BB["blackbox_d<br/>SCHED_FIFO"]
  VRM -->|"MsgSend / Pulse"| BB
  WD["watchdog_d"] -->|"heartbeat pulses"| SRM
  WD -->|"heartbeat pulses"| VRM
  WD -->|"heartbeat pulses"| BB
  WD -.->|"millisecond restart"| SRM
  WD -.->|"millisecond restart"| VRM
  WD -.->|"millisecond restart"| BB
  BB --> Cap["Zero-loss capture<br/>captures/*.bin"]
  P2["Phase 2: Pixel 10 + Gemini Nano"] -.->|"offline incident summaries"| Cap
```

| Component | Path / policy | Role |
| --- | --- | --- |
| `starlink_rm` | `/dev/starlink` | QNX resource manager. A poller thread calls the dish's local gRPC API (`SpaceX.API.Device.Device/Handle`, `get_status`) over a zero-dependency C++17 HTTP/2 (h2c) + protobuf client and publishes live JSON. Reports `awaiting_live_dish` whenever the dish is unreachable. |
| `vehicle_rm` | `/dev/vehicle` | Ingests live Pixel 10 GPS / IMU frames (coming next). |
| `blackbox_d` | `SCHED_FIFO` | Fuses both feeds over native `MsgSend` / `MsgReceive`, records a zero-loss ring buffer, and timestamps with `ClockCycles()`. |
| `watchdog_d` | pulse heartbeats | Restarts a killed service in milliseconds with zero dropped frames. |
| Phase 2 companion | Pixel 10 + Gemini Nano | Offline, on-device incident summaries — decoupled from the real-time path. |

Day 1 ships `starlink_rm` and `jitter_bench` so the QNX 8.0 toolchain, resource-manager path, and `ClockCycles()` determinism numbers can be verified immediately.

## Build & run (QNX SDP 8.0 + VirtualBox on Windows)

### 1. Load the SDP and boot a QNX 8.0 VM

Install [VirtualBox](https://www.virtualbox.org/) and make sure `VBoxManage` is on your `PATH` (default: `C:\Program Files\Oracle\VirtualBox`).

Open **Command Prompt (`cmd`)** and load the SDP environment (adjust the path if you installed it elsewhere):

```bat
C:\Users\pinar\qnx800\qnxsdp-env.bat
q++ -V
```

You should see the QNX 8.0 compiler targets, including `gcc_ntox86_64`.

Build and boot the x86_64 VirtualBox image:

```bat
mkdir C:\Users\pinar\qnx-vm && cd C:\Users\pinar\qnx-vm
mkqnximage --type=vbox --arch=x86_64 --build
mkqnximage --run
```

In a second `cmd` window, load the SDP again, then:

```bat
C:\Users\pinar\qnx800\qnxsdp-env.bat
mkqnximage --getip
ssh qnxuser@<that-ip>
```

### 2. Cross-compile on the Windows host

From this repository, with the SDP environment still loaded:

```bat
cd C:\path\to\starpulse-qnx
make
```

This produces:

- `bin/starlink_rm` — resource manager for `/dev/starlink`
- `bin/jitter_bench` — `SCHED_FIFO` IPC + wakeup-jitter benchmark

### 3. Copy to the VM and run

```bat
make deploy QNX_IP=<address from mkqnximage --getip>
ssh qnxuser@<that-ip>
```

On the QNX target (root is required to attach `/dev/starlink` and to run `SCHED_FIFO`):

```sh
cd /tmp/starpulse
on -u root ./jitter_bench
./starlink_rm --once                       # one live poll, JSON to stdout (exit 0 = live)
on -u root ./starlink_rm --interval-ms 500 &
cat /dev/starlink
```

`starlink_rm` flags: `--host <ip>` (default `127.0.0.1`), `--port <port>` (default `9200`), `--interval-ms <ms>` (default `500`), `--once`.

### Reaching the dish from the VM

The VirtualBox host-only VM cannot route to the dish directly, so forward it from the laptop (which is on the Starlink Wi-Fi) with an SSH reverse tunnel, then poll `127.0.0.1:9200` inside QNX:

```bat
ssh -c aes128-ctr -o MACs=hmac-sha2-256 -R 9200:192.168.100.1:9200 root@192.168.56.101
```

If the VM gets a bridged/NAT route to `192.168.100.1`, use `--host 192.168.100.1` instead.

### `/dev/starlink` output

When live, each read returns one JSON document decoded from the dish's real `DishGetStatusResponse`: `state`, `device_id`, `hardware_version`, `software_version`, `uptime_s`, `pop_ping_latency_ms`, `pop_ping_drop_rate`, `downlink_throughput_bps` / `uplink_throughput_bps` (+ Mbps), `boresight_azimuth_deg` / `boresight_elevation_deg`, `is_snr_above_noise_floor`, `is_snr_persistently_low`, `eth_speed_mbps`, `obstruction{...}`, `outage{...}`, `gps{...}`, active `alerts[]`, plus `poll_latency_us` measured on QNX.

When the dish is unreachable or a poll fails, it returns only:

```json
{"connected":false,"status":"awaiting_live_dish","target":"127.0.0.1:9200"}
```

That is an explicit disconnected state, not placeholder telemetry. Protobuf field numbers come from the public `spacex/api/device/{device,dish,common}.proto` (see `src/starlink_rm/starlink_grpc.hpp`).

## Evidence of QNX Use

StarPulse QNX is written against the QNX Neutrino 8.0 microkernel — not a POSIX-only subset that could be rebuilt on Linux.

| Area | Headers | APIs / primitives | Files |
| --- | --- | --- | --- |
| Cycle-accurate timing | `<sys/neutrino.h>`, `<sys/syspage.h>` | `ClockCycles()`, `SYSPAGE_ENTRY(qtime)->cycles_per_sec` | `src/common/qnx_timing.hpp`, `src/bench/jitter_bench.cpp` |
| Resource manager | `<sys/iofunc.h>`, `<sys/dispatch.h>`, `<sys/neutrino.h>` | `dispatch_create()`, `iofunc_func_init()`, `iofunc_attr_init()`, `resmgr_attach()` (`/dev/starlink`), `dispatch_context_alloc()`, `dispatch_block()`, `dispatch_handler()`, `iofunc_read_verify()`, `_IO_READ_GET_NBYTES()`, `MsgReply()` + `_RESMGR_NOREPLY` from a per-OCB snapshot, `io_funcs.read` + `io_funcs.read64` + `io_funcs.close_ocb` / `iofunc_close_ocb_default()` | `src/starlink_rm/main.cpp` |
| Networking (io-sock) | `<sys/socket.h>`, `<netinet/in.h>`, `<netdb.h>`, `<poll.h>` | `getaddrinfo()`, non-blocking `connect()` + `poll()`, `SO_RCVTIMEO`/`SO_SNDTIMEO`, `TCP_NODELAY`, `MSG_NOSIGNAL`; hand-written HTTP/2 framing, HPACK encoder, gRPC + protobuf codec (link `-lsocket`) | `src/starlink_rm/starlink_grpc.cpp`, `src/starlink_rm/proto_wire.hpp` |
| Native IPC | `<sys/neutrino.h>`, `<sys/iomsg.h>` | `ChannelCreate()`, `ConnectAttach(..., _NTO_SIDE_CHANNEL, ...)`, `MsgSend()`, `MsgReceive()`, `MsgReply()`, `ConnectDetach()`, `ChannelDestroy()`, custom types above `_IO_MAX`, pulse codes from `_PULSE_CODE_MINAVAIL` | `src/common/ipc_protocol.hpp`, `src/bench/jitter_bench.cpp` |
| Real-time scheduling | `<pthread.h>`, `<sched.h>` | `SCHED_FIFO`, `PTHREAD_EXPLICIT_SCHED`, `pthread_setschedparam()`, `clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, ...)` | `src/bench/jitter_bench.cpp`, later `blackbox_d` / `watchdog_d` |

Toolchain: `q++ -Vgcc_ntox86_64 -std=c++17` (QNX SDP 8.0). See the `Makefile`.

## License

MIT © 2026 Kevin Pinard. See [LICENSE](LICENSE).
