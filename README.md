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
| `starlink_rm` | `/dev/starlink` | QNX resource manager. Polls the dish gRPC API and emits pulses on obstruction or dropout. Day 1 mounts the device and reports `awaiting_live_dish` until a real session is attached. |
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
on -u root ./starlink_rm &
cat /dev/starlink
```

Until a live Starlink Mini gRPC session is attached, `cat /dev/starlink` returns only:

```json
{"connected":false,"status":"awaiting_live_dish"}
```

That is an explicit disconnected state, not placeholder telemetry.

## Evidence of QNX Use

StarPulse QNX is written against the QNX Neutrino 8.0 microkernel — not a POSIX-only subset that could be rebuilt on Linux.

| Area | Headers | APIs / primitives | Files |
| --- | --- | --- | --- |
| Cycle-accurate timing | `<sys/neutrino.h>`, `<sys/syspage.h>` | `ClockCycles()`, `SYSPAGE_ENTRY(qtime)->cycles_per_sec` | `src/common/qnx_timing.hpp`, `src/bench/jitter_bench.cpp` |
| Resource manager | `<sys/iofunc.h>`, `<sys/dispatch.h>`, `<sys/neutrino.h>` | `dispatch_create()`, `iofunc_func_init()`, `iofunc_attr_init()`, `resmgr_attach()` (`/dev/starlink`), `dispatch_context_alloc()`, `dispatch_block()`, `dispatch_handler()`, `iofunc_read_verify()`, `_IO_READ_GET_NBYTES()`, `SETIOV()`, `_IO_SET_READ_NBYTES()`, `_RESMGR_NPARTS()`, `io_funcs.read` + `io_funcs.read64` | `src/starlink_rm/main.cpp` |
| Native IPC | `<sys/neutrino.h>`, `<sys/iomsg.h>` | `ChannelCreate()`, `ConnectAttach(..., _NTO_SIDE_CHANNEL, ...)`, `MsgSend()`, `MsgReceive()`, `MsgReply()`, `ConnectDetach()`, `ChannelDestroy()`, custom types above `_IO_MAX`, pulse codes from `_PULSE_CODE_MINAVAIL` | `src/common/ipc_protocol.hpp`, `src/bench/jitter_bench.cpp` |
| Real-time scheduling | `<pthread.h>`, `<sched.h>` | `SCHED_FIFO`, `PTHREAD_EXPLICIT_SCHED`, `pthread_setschedparam()`, `clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, ...)` | `src/bench/jitter_bench.cpp`, later `blackbox_d` / `watchdog_d` |

Toolchain: `q++ -Vgcc_ntox86_64 -std=c++17` (QNX SDP 8.0). See the `Makefile`.

## License

MIT © 2026 Kevin Pinard. See [LICENSE](LICENSE).
