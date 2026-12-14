# Build a Deterministic Vehicle Satellite Black Box on QNX 8.0 (`StarPulse QNX`)

A reproducible QNX 8.0 codelab for the [QNX Global Hackathon](https://qnx.devpost.com/) — Automotive & Mobility track.

> [!TIP]
> **10-minute judge path (no dish needed).** All of this runs in the QNX 8.0 VirtualBox VM with no Starlink dish and no phone. Full setup is in [Prerequisites](#prerequisites--qnx-sdp-80-environment-setup) and Steps 1–4 below.
>
> 1. **Build** on the Windows host with the SDP environment loaded, then deploy (see [Step 2 of the prerequisites](#2-build-and-boot-a-qnx-80-x86_64-virtualbox-vm) for the ssh flags and VM address):
>    ```bat
>    make
>    make deploy QNX_IP=192.168.56.101
>    ```
> 2. **IPC round trip:** in the QNX shell, `cd /tmp/starpulse && on -u root ./jitter_bench`. Expect a `ClockCycles frequency` line and an `IPC round-trip  (MsgSend / MsgReceive / MsgReply)` block with `samples`, `min`, `p50`, `p95`, `p99` and `max` in µs, then a `Wakeup jitter` block. The verified run is in [Verified numbers](#verified-numbers-qnx-80-x86_64-virtualbox-target-sdp-ga806-10000-ipc-samples-sched_fifo-20); your VM will differ.
> 3. **Real-time path:** `on -u root ./rt_path_bench --samples 2000` (about 25 s). Expect a table with one row per test (timer-pulse wake-up, pulse hand-off, `MsgSend/Reply round trip`, `/dev` reads, load comparison), columns `min avg p50 p99 p99.9 max` in µs and missed deadlines, then a `Notes:` section with the policy and priority each thread really ran at. The `/dev/starlink` and `/dev/vehicle` read rows are skipped unless those resource managers are running (Steps 2 and 3).
> 4. **The 250 ms monitor loop:** `on -u root ./outage_monitor --ticks 40`. Expect a startup line `outage_monitor: running: pulse every 250 ms ... (SCHED_FIFO prio 18) ...`, about 10 s of 250 ms ticks, then the `/metrics` JSON on stdout (`tick_count`, `p50_us` / `p95_us` / `p99_us` / `max_us` tick jitter, `loop_latency`, `sched_policy`, `sched_priority`, `threads`), and exit. With no dish or phone, the device reads report the resource managers as unavailable; that is expected.
>
> Run as root (or with `on -u root`): without root, `SCHED_FIFO` is not granted and `jitter_bench` exits.

This is my first C++17 project on QNX 8.0. If I can mount two resource managers, fire a `SCHED_FIFO` timer pulse, and log a real Starlink Mini dropout from a moving car, you can too. Every command, flag, header, and number below comes from this repo and from a real QNX 8.0 x86_64 target (QNX SDP 8.0, GA8.0.6 install) — no synthetic telemetry, no placeholder metrics, no "sample output" I didn't actually measure.

**What you'll build.** A microkernel black box that fuses live Starlink Mini dish diagnostics with Pixel 10 vehicle motion, detects outages in real time, and records a zero-loss JSONL log through dead zones.

**Time.** About 30–45 minutes once QNX SDP 8.0 and a target VM are installed. The first-time SDP + image build is longer; this guide assumes you can already load `qnxsdp-env` and boot a VM.

**Target.** QNX SDP 8.0 (GA8.0.6 install), `q++ -Vgcc_ntox86_64`, and a QNX 8.0 x86_64 target VM in VirtualBox at `192.168.56.101`. `mkqnximage` also supports `--type=qemu`; the commands below use the VirtualBox path we actually ran.

**Why an RTOS matters here.** A moving vehicle doesn't get to retry a dropped packet in comfort. When a tree line, overpass, or roof-rack shadow knocks the dish, you need a scheduler that still wakes up on time, IPC that stays in the microseconds, and a log that `fsync`s the incident with the GPS pin that was current when it happened. That's what QNX 8.0 is for. Linux userspace can plot a chart. A Neutrino resource manager *is* the device.

StarPulse QNX uses that to work as a **drive-tested Starlink coverage logger**: at 60 mph a car moves about 6.7 m per 250 ms tick, so the dish reading and the GPS fix have to be sampled on the same deterministic tick, or a signal drop lands on the wrong stretch of road. `/metrics` reports that GPS-to-dish gap as `gps_dish_skew`.

---

## Architecture

```mermaid
flowchart TB
  subgraph HW["Live hardware"]
    Dish["Starlink Mini<br/>192.168.100.1:9200 gRPC<br/>SpaceX.API.Device.Device/Handle get_status"]
    Pixel["Pixel 10 companion app<br/>GPS + IMU at 10 Hz UDP :9201<br/>Camry-style monochrome speedometer<br/>Live route trail<br/>Gemini Nano offline black box"]
  end

  subgraph Host["Windows laptop (Starlink Wi-Fi + VirtualBox host-only)"]
    Tunnel["ssh -R 9200:192.168.100.1:9200"]
    Relay["scripts/laptop_relay.py<br/>UDP :9201 and TCP :9202"]
    HUD["Mission Control HUD<br/>http://127.0.0.1:9202/"]
  end

  subgraph QNX["QNX 8.0 x86_64 VM (SDP GA8.0.6) — 192.168.56.101"]
    SRM["starlink_rm<br/>/dev/starlink"]
    VRM["vehicle_rm<br/>/dev/vehicle"]
    OM["outage_monitor<br/>SCHED_FIFO priority 18<br/>250 ms timer pulse<br/>slogger2<br/>/tmp/starpulse_blackbox.jsonl<br/>/tmp/starpulse_drive_capture.jsonl<br/>HTTP :9202"]
  end

  Dish -->|"gRPC DishGetStatusResponse"| Tunnel
  Tunnel -->|"127.0.0.1:9200 inside the VM"| SRM
  Pixel -->|"JSON datagrams"| Relay
  Relay -->|"UDP 0.0.0.0:9201"| VRM
  SRM -->|"open / read = MsgSend _IO_READ"| OM
  VRM -->|"open / read = MsgSend _IO_READ"| OM
  OM -->|"HTTP /starlink /vehicle /events /metrics /capture /reports"| Relay
  Relay --> HUD
  Relay --> Pixel
```

The rule baked into every process: if the dish or the phone hasn't produced a real value, the document says so (`awaiting_live_dish`, `awaiting_pixel_telemetry`) and the field is omitted or `null`. Nothing is invented to look "demo ready."

---

## Prerequisites & QNX SDP 8.0 environment setup

| You need | Notes |
| --- | --- |
| QNX SDP 8.0 | Verified with GA8.0.6 on Windows. Load `qnxsdp-env.bat` (Windows) or `qnxsdp-env.sh` (Linux / macOS) from your SDP install. |
| VirtualBox + `VBoxManage` on `PATH` | Default Windows path: `C:\Program Files\Oracle\VirtualBox`. |
| This repository | Clone or unzip it anywhere, e.g. `%USERPROFILE%\starpulse-qnx`. |
| A Starlink Mini on the same LAN | Local gRPC at `192.168.100.1:9200`. |
| Optional: a Google Pixel 10 | For `/dev/vehicle`, the Camry-style speedometer, and the on-device black box. The QNX dish path works without it. |

### Hardware for the live drive demo

To repeat the live drive demo, you need:

- **A Starlink Mini (current generation) dish**, with an active service plan that allows use while moving. The dish used for this project is a first-generation Mini (it reports hardware version `mini1_panda_prod2`). Its Wi-Fi router is built into the dish, and the laptop and phone join that Wi-Fi. The dish answers status requests at `192.168.100.1:9200`.
- **A car mount for the dish**, to hold it on the roof with a clear view of the sky.
- **A power adapter or cable whose dish end fits the Starlink Mini's power port.** The current Starlink Mini takes power through a DC barrel jack, rated **12–48 V DC, 60 W** (average draw 25–40 W), and the kit includes a DC power cable and an AC power supply. To power it over USB-C instead, use Starlink's USB-C to Barrel Jack Cable Accessory with a **100 W USB Power Delivery (PD) source at 20 V / 5 A minimum**. (The newer Starlink Mini 2, announced in November 2026, uses USB-C at 60 W instead of the barrel jack.) Power figures: [Starlink Mini specifications](https://starlink.com/specifications?spec=5) and [How can I power my Starlink Mini?](https://starlink.com/support/article/a7fe6525-5356-a837-48e6-33df176cdbc5).
- **An Android phone** (a Google Pixel 10 was used). The StarPulse app needs Android 10 (API 29) or newer, GPS and motion sensors, and Precise location permission. On-device Gemini Nano is optional: if it isn't available, the app labels its summaries as an on-device template.
- **A Windows laptop running the QNX 8.0 VM** (QNX SDP 8.0, VirtualBox, Python 3). QNX 8.0 runs only inside the VirtualBox VM on the laptop; the car and the dish do not run QNX.

**No dish? Run the QNX part without hardware.** This repository has no replay or simulation mode that feeds a recorded drive back into QNX, and the real drive captures are not published (they are git-ignored because they contain real locations). You can still build and run the QNX 8.0 stack in the VirtualBox VM and measure its real-time behavior: `jitter_bench` and `rt_path_bench` need no dish or phone (see [Static benchmark: `rt_path_bench`](#static-benchmark-rt_path_bench)). With no dish connected, `starlink_rm` publishes `{"connected":false,"status":"awaiting_live_dish",...}` instead of any placeholder data, and `vehicle_rm` reports `awaiting_pixel_telemetry` until the phone sends frames.

### 1. Load the SDP and confirm the compiler

On Windows, in **Command Prompt (`cmd`)** — adjust the path if you installed the SDP elsewhere:

```bat
%USERPROFILE%\qnx800\qnxsdp-env.bat
q++ -V
```

You should see the QNX 8.0 compiler targets, including `gcc_ntox86_64`.

On Linux or macOS, source the matching script from your SDP install, then run the same `q++ -V` check:

```sh
source /path/to/qnx800/qnxsdp-env.sh
q++ -V
```

### 2. Build and boot a QNX 8.0 x86_64 VirtualBox VM

```bat
mkdir %USERPROFILE%\qnx-vm && cd /d %USERPROFILE%\qnx-vm
mkqnximage --type=vbox --arch=x86_64 --build
mkqnximage --run
```

In a second `cmd` window, load the SDP again and read the VM address:

```bat
%USERPROFILE%\qnx800\qnxsdp-env.bat
mkqnximage --getip
```

This lab uses `192.168.56.101` (VirtualBox host-only). Substitute whatever `mkqnximage --getip` prints.

`make deploy` SSHes as `root` by default (`QNX_USER ?= root` in the `Makefile`). Windows OpenSSH and the QNX 8.0 `sshd` do not agree on a default cipher/MAC, so every `ssh` / `scp` in this repo passes explicit flags:

```bat
ssh -c aes128-ctr -o MACs=hmac-sha2-256 root@192.168.56.101
```

Those flags are the `Makefile`'s `SSH_OPTS`. Use `-o MACs=hmac-sha2-256`, not `-m hmac-sha2-256` — Windows `scp` rejects `-m`. If you log in as `qnxuser` instead, prefix privileged commands with `on -u root` (needed to `resmgr_attach` and to run `SCHED_FIFO`).

### 3. Cross-compile the binaries

From the repository, with the SDP environment still loaded:

```bat
cd %USERPROFILE%\starpulse-qnx
make
```

That is the whole build. The `Makefile` expands to `q++ -Vgcc_ntox86_64 -std=gnu++17 -D_QNX_SOURCE -O2 -Wall -Wextra -Isrc/common` and produces:

| Binary | Role |
| --- | --- |
| `bin/jitter_bench` | `SCHED_FIFO` IPC + wakeup-jitter benchmark |
| `bin/rt_path_bench` | Static benchmark of the real-time path (Step 4b) |
| `bin/starlink_rm` | Resource manager for `/dev/starlink` (links `-lsocket`) |
| `bin/vehicle_rm` | Resource manager for `/dev/vehicle` (links `-lsocket`) |
| `bin/outage_monitor` | Real-time detector, black box, HTTP bridge (links `-lsocket -lslog2`) |

We use `-std=gnu++17 -D_QNX_SOURCE` (not a bare `-std=c++17`) so POSIX/QNX clock APIs such as `clock_nanosleep` and `ClockCycles` are visible under C++17. To drop the `slogger2` dependency, build with `make SLOG2=0` (defines `STARPULSE_NO_SLOG2`; stderr logging only).

Deploy them to the VM:

```bat
make deploy QNX_IP=192.168.56.101
```

Which is:

```bat
ssh -c aes128-ctr -o MACs=hmac-sha2-256 root@192.168.56.101 "mkdir -p /tmp/starpulse"
scp -c aes128-ctr -o MACs=hmac-sha2-256 bin/starlink_rm bin/jitter_bench bin/vehicle_rm bin/outage_monitor bin/rt_path_bench root@192.168.56.101:/tmp/starpulse/
```

---

## Step 1 — Verify deterministic QNX IPC (`jitter_bench`)

Before talking to a dish, prove the microkernel itself is deterministic. `src/bench/jitter_bench.cpp` is a Day-1 on-target bench: it measures real `MsgSend` / `MsgReceive` / `MsgReply` round-trip latency and `clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME)` 1 ms wakeup jitter. Both are stamped with `ClockCycles()` and converted to microseconds via `SYSPAGE_ENTRY(qtime)->cycles_per_sec` (`src/common/qnx_timing.hpp`). There is no seed data.

The client and server threads both run `SCHED_FIFO` priority 20 (`kFifoPriority`), set with `pthread_setschedparam` and `pthread_attr_setschedpolicy`. The server loops on `MsgReceive`; the client times `MsgSend` of a `starpulse::ipc::BenchPing` (custom type `kBenchPing = _IO_MAX + 4`, so it never collides with the resource-manager I/O protocol). Defaults: 10,000 IPC samples, 5,000 sleep samples, 100 warmup iterations discarded.

### Compile (already done by `make`)

```bat
q++ -Vgcc_ntox86_64 -std=gnu++17 -D_QNX_SOURCE -O2 -Wall -Wextra -Isrc/common -o bin/jitter_bench src/bench/jitter_bench.cpp
```

### Copy and run on QNX 8.0

```sh
cd /tmp/starpulse
./jitter_bench
```

Optional: `./jitter_bench --samples 10000 --sleep-samples 5000`. Run as root (or `on -u root ./jitter_bench`); without it, `pthread_setschedparam(..., SCHED_FIFO, ...)` fails and the binary exits.

### Verified numbers (QNX 8.0 x86_64 VirtualBox target, SDP GA8.0.6, 10,000 IPC samples, `SCHED_FIFO` 20)

> **Newer run:** on Dec 14, 2026, `jitter_bench` measured IPC round trip **p50 1.810 µs, p95 3.564 µs**, p99 118.766 µs, max 647.353 µs (10,000 samples). Measured Dec 14, 2026, parked, QNX SDP 8.0 (GA8.0.6) x86_64 in a VirtualBox VM on a Windows laptop (VirtualBox/Windows schedules the VM). See [docs/results/](results/README.md). The Dec 2 numbers below are kept as the earlier verified run.

Measured on this project's target on December 2, 2026, with `ClockCycles()`:

| IPC round-trip (`MsgSend` / `MsgReceive` / `MsgReply`) | Time |
| --- | ---: |
| min | 1.718 µs |
| **p50** | **3.591 µs** |
| **p95** | **4.391 µs** |

Your own run will also print a "Wakeup jitter (`clock_nanosleep` 1 ms, `TIMER_ABSTIME`)" block and a `ClockCycles frequency` taken from the syspage. Those values depend on the host CPU and VM load, so I am not putting a number here I didn't keep. The IPC distribution is the headline: a native Neutrino message stays in the low microseconds, which is why a 250 ms outage loop later in this lab has budget to spare.

---

## Step 2 — Build and mount `/dev/starlink` (`starlink_rm`)

`starlink_rm` is a proper QNX resource manager. It mounts `/dev/starlink`, and a `cat` of that path is a real `_IO_READ` `MsgSend` into the process — the same way you'd talk to a serial driver.

### How it works

In `src/starlink_rm/main.cpp`:

1. `dispatch_create()` builds the dispatch context.
2. `iofunc_func_init()` + `iofunc_attr_init(&g_attr, S_IFNAM | 0666, ...)` set up the POSIX-layer attributes.
3. `resmgr_attach(dpp, &rattr, "/dev/starlink", _FTYPE_ANY, 0, ...)` publishes the device.
4. A custom `io_read` (also wired as `io_funcs.read64`) takes a **per-OCB snapshot** of the latest JSON so a multi-chunk read never tears a document mid-update, then replies with `MsgReply` and returns `_RESMGR_NOREPLY`.
5. `dispatch_context_alloc` / `dispatch_block` / `dispatch_handler` run the receive loop.

A poller thread calls the dish's local gRPC API — `SpaceX.API.Device.Device/Handle` with `Request{get_status:{}}` — over a **zero-dependency** C++17 HTTP/2 cleartext (h2c, prior knowledge) + protobuf client (`src/starlink_rm/starlink_grpc.cpp`, wire codec in `src/starlink_rm/proto_wire.hpp`). No gRPC library, no protobuf compiler, no Boost. Field numbers come from the public `spacex/api/device/{device,dish,common}.proto` definitions, and unknown fields are skipped so newer firmware keeps decoding.

Default listen target is `127.0.0.1:9200` (the far side of the SSH reverse tunnel). Poll period defaults to 500 ms (`--interval-ms`). If the dish is unreachable, `/dev/starlink` returns only:

```json
{"connected":false,"status":"awaiting_live_dish","target":"127.0.0.1:9200"}
```

That is an explicit disconnected state, not placeholder ping/SNR/throughput.

### Compile

```bat
q++ -Vgcc_ntox86_64 -std=gnu++17 -D_QNX_SOURCE -O2 -Wall -Wextra -Isrc/common -o bin/starlink_rm src/starlink_rm/main.cpp src/starlink_rm/starlink_grpc.cpp -lsocket
```

### Reverse-tunnel the dish into the VM

The VirtualBox host-only VM cannot route to `192.168.100.1` directly. From the laptop (which is on the Starlink Wi-Fi), leave this tunnel up in its own window:

```bat
ssh -c aes128-ctr -o MACs=hmac-sha2-256 -R 9200:192.168.100.1:9200 root@192.168.56.101
```

If the VM itself can reach the dish (bridged/NAT), skip the tunnel and pass `--host 192.168.100.1`.

### Run and verify

On the QNX target:

```sh
cd /tmp/starpulse
./starlink_rm --once                       # one live poll, JSON on stdout; exit 0 = live
./starlink_rm --interval-ms 500 &          # mounts /dev/starlink (needs root)
cat /dev/starlink
```

Flags: `--host <ip>` (default `127.0.0.1`), `--port <port>` (default `9200`), `--interval-ms <ms>` (default `500`, range 50–3600000), `--once` (no mount, no root needed).

On a live Mini you should see a real `DishGetStatusResponse` decoded as JSON: `state`, `device_id`, `hardware_version`, `software_version`, `uptime_s`, `pop_ping_latency_ms`, `pop_ping_drop_rate`, downlink/uplink throughput, boresight, SNR flags, `obstruction{...}`, `outage{...}`, `gps{...}`, `alerts[]`, plus `poll_latency_us` measured on QNX. This project's Mini identified as `mini1_panda_prod2` on firmware `2026.11.12.mr91205` (later also `2026.11.22.cr91938.1`). Current firmware often nests obstruction/GPS and **omits** the legacy 12-wedge arrays (`wedge_fraction_obstructed` / `wedge_abs_fraction_obstructed`, proto fields 2 and 3, now `reserved`). When the dish does not send them, we omit them — we never fill twelve zeros. The Pixel app no longer draws a 12-wedge radar; it shows live `fraction_obstructed` in telemetry and a signal-drop list instead.

---

## Step 3 — Build and mount `/dev/vehicle` (`vehicle_rm`)

`vehicle_rm` is the second resource manager: same `dispatch_create` / `iofunc_attr_init` / `resmgr_attach("/dev/vehicle")` / per-OCB `MsgReply` + `_RESMGR_NOREPLY` pattern, plus a UDP ingest thread on `0.0.0.0:9201`.

The Pixel 10 companion app (`android/`, `VehicleTelemetryStreamer.kt`) streams one JSON object per datagram at 10 Hz. Compact keys include `seq`, `t_ms`, `mono_ns`, `fix`, `prov`, `lat`, `lon`, `spd_mps`, `spd_mph`, `brg_deg`, `alt_m`, `acc_m`, `g`, `g_lon`, `g_lat`, `pitch_deg`, `roll_deg`, `yaw_deg`, `yaw_rate_dps`. Friendly aliases such as `speed_mph` are also accepted. Values are copied verbatim into stable names; anything the phone did not send is JSON `null`. Each accepted frame is stamped with QNX `CLOCK_REALTIME` ms, `CLOCK_MONOTONIC` ns, and `ClockCycles()`.

### States — no fake data

| Condition | `/dev/vehicle` |
| --- | --- |
| No frame yet | `{"connected":false,"status":"awaiting_pixel_telemetry","port":9201}` |
| No frame for more than 5 s (`--stale-ms`, default 5000) | `{"connected":false,"status":"stale_pixel_telemetry",...,"last_frame":{...}}` |
| Live | `{"connected":true,"status":"live",...}` plus `received_at_unix_ms`, `rx_clock_cycles`, `age_ms`, `packets_rx`, `packets_rejected`, `seq_gaps`, `rx_hz_1s`, `g_peak_1s` |

`g_peak_1s` is the peak of the real `g` values over the last second, not a made-up shock score.

### Compile

```bat
q++ -Vgcc_ntox86_64 -std=gnu++17 -D_QNX_SOURCE -O2 -Wall -Wextra -Isrc/common -o bin/vehicle_rm src/vehicle_rm/main.cpp -lsocket
```

### Run and verify

```sh
cd /tmp/starpulse
./vehicle_rm &                             # mounts /dev/vehicle, UDP 0.0.0.0:9201
cat /dev/vehicle
```

Right after start, before the phone is streaming, you **must** see `awaiting_pixel_telemetry`. That is the correct answer. Then, with the laptop relay and Pixel app running (Step 5):

```sh
./vehicle_rm --once --timeout-ms 10000     # wait for one real Pixel frame, print it (no mount)
cat /dev/vehicle                           # now status: live
```

Flags: `--port <udp>` (default `9201`), `--stale-ms <ms>` (default `5000`), `--once`, `--timeout-ms <ms>` (default `10000`), `--mirror <file>` (atomic rename every `--mirror-ms`, default 250).

---

## Step 4 — Run `outage_monitor` and real-time timer pulses

This is the real-time core. `outage_monitor` does not spin or sleep in a `while` loop hoping the clock is kind. It asks the kernel to deliver a pulse.

### The 250 ms pulse loop (`SCHED_FIFO` priority 18)

From `src/outage_monitor/main.cpp`:

1. The HTTP thread is created **first**, so it keeps the default priority and does not inherit the real-time policy.
2. The main thread calls the QNX-native `SchedSet(0, 0, SCHED_FIFO, ...)` at `--prio` (default 18) and reads the result back with `SchedGet()`. Without root, a warning is printed and the loop still runs, just not as FIFO. A disk-writer thread (`SCHED_FIFO` 12, `--writer-prio`) is created before this, so black-box and capture writes never run on the loop.
3. `name_attach(nullptr, "starpulse_monitor", 0)` creates the channel and names it, so `starlink_rm` can send data-ready pulses. If that fails, the monitor falls back to `ChannelCreate(0)`. Then `ConnectAttach(0, 0, chid, _NTO_SIDE_CHANNEL, 0)`.
4. `SIGEV_PULSE_INIT(&ev, coid, prio, starpulse::ipc::kPulseHeartbeat, 0)` — pulse code `_PULSE_CODE_MINAVAIL + 2`.
5. `timer_create(CLOCK_MONOTONIC, &ev, &timer_id)` and `timer_settime` with a 250 ms interval (`--period-ms`).
6. The loop blocks in `MsgReceive()`. It replies `EOK` to `name_open()`'s `_IO_CONNECT`, records the data-ready pulses' hand-off latency, and runs a tick only on the timer pulse. On each heartbeat it stamps `ClockCycles()`, `open`/`read`/`close`s `/dev/starlink` and `/dev/vehicle` (each read is an `_IO_READ` `MsgSend` to the resource manager), records tick jitter (`|interval − 250 ms|`) and loop latency, then runs incident detection.

Incidents are **edge-triggered**: each fires once per occurrence and re-arms when the condition clears.

| Event | Condition (defaults) |
| --- | --- |
| `STARLINK_DROP` | Dish `connected` goes true → false (includes `starlink_rm` disappearing) |
| `SKY_OBSTRUCTION` | `obstruction.currently_obstructed == true` |
| `HIGH_PACKET_LOSS` | `pop_ping_drop_rate >= 0.25` |
| `LATENCY_SPIKE` | `pop_ping_latency_ms >= 150` |
| `ROAD_SHOCK_GFORCE` | Pixel `accel_g`, or its 1 s peak, `>= 1.65` while `speed_mph >= 3` (`--shock-g`, `--shock-min-mph`; `0` = any speed) |

Each incident becomes one JSONL line that the io_writer thread appends and `fsync`s to **`/tmp/starpulse_blackbox.jsonl`**. The line holds `event`, `detail`, `unix_ms`, `qnx_mono_ns`, `tick`, `tick_clock_cycles`, `tick_interval_us`, `tick_jitter_us`, `device_read_us`, and the full `starlink` and `vehicle` documents exactly as read. The latest 50 incidents stay in memory. Each one is also logged to `slogger2` (`slog2_register` / `slog2c`, buffer set name `starpulse_outage_monitor`):

```sh
slog2info -b starpulse_outage_monitor
```

A second JSONL, **`/tmp/starpulse_drive_capture.jsonl`**, records one line per 4 Hz tick, but only while `/dev/starlink` or `/dev/vehicle` is live (`--capture <path>`, `--no-capture` to disable). It is not a black-box of incidents; it is the continuous drive tape.

### Compile

```bat
q++ -Vgcc_ntox86_64 -std=gnu++17 -D_QNX_SOURCE -O2 -Wall -Wextra -Isrc/common -o bin/outage_monitor src/outage_monitor/main.cpp -lsocket -lslog2
```

### Run

```sh
cd /tmp/starpulse
./outage_monitor &
```

You should see a log line similar to: pulse every 250 ms, `SCHED_FIFO` prio 18, HTTP `0.0.0.0:9202`, black box `/tmp/starpulse_blackbox.jsonl`.

Flags: `--http-port` (default `9202`), `--log` (default `/tmp/starpulse_blackbox.jsonl`), `--period-ms` (default `250`), `--prio` (default `18`), `--starlink` / `--vehicle` (document paths), `--shock-g` (`1.65`), `--shock-min-mph` (`3`), `--ticks <n>` (exit after *n* ticks and print `/metrics` JSON — useful as a smoke test), `--capture`, `--no-capture`, `--writer-prio` (default `12`, `0` = default scheduling).

### HTTP bridge (`:9202`, CORS `*`)

| Endpoint | Body |
| --- | --- |
| `GET /starlink` | Latest `/dev/starlink` document, plus top-level copies of nested obstruction / GPS fields the Pixel app reads |
| `GET /vehicle` | Latest `/dev/vehicle` document |
| `GET /events` | JSON array of real black-box incidents (latest 50) |
| `POST /reports`, `GET /reports` | **Drive Reports.** The Android app POSTs one compact JSON summary (≤ 64 KiB: session id, date, start/stop ET, distance, connected %, drop count, ping p50/p95, downsampled route and worst-section points, findings, next-drive checks, where-to-test-next, plus schema-2 `where` spots, `incidents`, `recs` and `hubs`; new fields need no QNX rebuild because the validator only bounds the fields it knows) when someone taps **Generate Report**; nothing is added during a drive. `outage_monitor` validates and bounds it, replaces a row with the same session id, keeps the newest 50 in memory and appends to a JSON-lines file (`--reports <path>`, default `/tmp/starpulse_drive_reports.jsonl`, which may not survive a reboot on QNX tmpfs, so pass a persistent path to keep reports). `GET /reports` returns the list as a JSON array, oldest first. `201` on add, `400` invalid, `413` too large |
| `GET /metrics` | `tick_count`, `p50_us` / `p95_us` / `p99_us` / `max_us` jitter, `loop_latency{}`, `pulses_missed`, link flags, `event_count`, `blackbox_path`, `sched_policy`, `sched_priority`, `threads[]`, `write_queue{}`, `data_ready{}`, `gps_dish_skew{}` / `vehicle_rx_dish_skew{}` (GPS-fix-to-dish-sample gap on the same tick, ms) |
| `GET /health` | `{"ok":true,"service":"starpulse_outage_monitor"}` |
| `GET /`, `GET /index.html` | Embedded Mission Control HUD (`text/html`, from `dashboard/index.html` via `src/outage_monitor/dashboard_html.hpp`) |
| `GET /capture` | Drive-capture JSONL (`application/x-ndjson`). `404` until the first live tick |

If a resource manager isn't running, its endpoint returns an explicit `{"connected":false,"status":"starlink_rm_unavailable",...}` or `vehicle_rm_unavailable` — again, not fake telemetry. After editing `dashboard/index.html`, run `python3 scripts/embed_dashboard.py` (and `--check` to verify) before `make`.

---

## Step 4b — Real-time priority bands and `rt_path_bench`

The 250 ms loop is only as good as the threads feeding it. StarPulse gives every thread on the telemetry path an explicit QNX priority band. Stamping and detection run as `SCHED_FIFO` above everything else; reporting runs in the background.

### Real-time priority bands

| Band | Thread (binary) | Policy / priority | Flag | Why |
| --- | --- | --- | --- | --- |
| Highest | UDP ingest (`vehicle_rm`) | `SCHED_FIFO` 20 | `--prio` | Each Pixel GPS/speed datagram is stamped with `ClockCycles()` / `CLOCK_MONOTONIC` the moment `recvfrom()` returns |
| | Dish poller (`starlink_rm`) | `SCHED_FIFO` 19 | `--prio` | 500 ms absolute-deadline `clock_nanosleep`, short socket timeouts; after each fresh sample it sends a data-ready pulse (`MsgSendPulse`) to `outage_monitor` |
| | Detector loop (`outage_monitor` main thread) | `SCHED_FIFO` 18 | `--prio` | 250 ms timer pulse (`timer_create` + `SIGEV_PULSE`), reads both devices, edge-triggered incidents |
| Inherited | `/dev/starlink` and `/dev/vehicle` dispatch threads | created at default 10, run at the caller's priority | — | Channels are created without `_NTO_CHF_FIXED_PRIORITY`, so QNX runs each `read()` at the reader's priority (18 for the monitor) |
| Background | Disk writer (`outage_monitor` io_writer) | `SCHED_FIFO` 12 | `--writer-prio` | Black-box append + `fsync` and drive capture, fed by a bounded 256-line queue so disk I/O can't hold up a 250 ms tick |
| Background | HTTP bridge, `vehicle_rm --mirror`, Drive Report storage | default 10 | — | Dashboard and app traffic never preempt telemetry |

How it's implemented (all in [`src/common/rt_sched.hpp`](../src/common/rt_sched.hpp)):

- Threads are created with `pthread_attr_setinheritsched(PTHREAD_EXPLICIT_SCHED)` + `pthread_attr_setschedpolicy` / `setschedparam`. The monitor's own loop thread uses the QNX-native `SchedSet(0, 0, SCHED_FIFO, ...)`, and every thread reports what it actually got with `SchedGet()` (including `sched_curpriority`, the priority it runs at right now).
- Locks shared between bands (`g_json_mutex`, `g_mutex`, the writer queue) are initialised as `PTHREAD_PRIO_INHERIT` mutexes, so a low-priority holder is boosted instead of stalling a real-time waiter.
- Pulses vs messages: one-way, non-blocking notifications are pulses (the 250 ms timer and the dish data-ready signal, code `kPulseDishSampleReady`). Synchronous snapshot fetches are messages (`read()` of `/dev/starlink` and `/dev/vehicle` is a `MsgSend`), and messages are what carry the caller's priority to the server.
- `outage_monitor` registers its channel with `name_attach("starpulse_monitor")`; `starlink_rm` finds it with `name_open()`. If either side is missing, nothing fails: the poller retries every 5 s and the monitor keeps its 250 ms timer.
- If a priority isn't granted (not root), the binary logs it and keeps running at the default priority.
- Priority `0` for any `--prio` / `--writer-prio` flag means "don't ask for real-time".

Every binary prints the policy and priority of each thread at startup. `GET /metrics` on `outage_monitor` adds `threads` (policy and priority of `rt_loop`, `io_writer` and `http`), `write_queue` (depth, peak, dropped), and `data_ready` (pulse count, poller-to-monitor hand-off latency, and how old the dish sample is at each tick). On QNX, `pidin -p starlink_rm`, `pidin -p vehicle_rm` and `pidin -p outage_monitor` show each thread's priority (`f` = FIFO).

### Static benchmark: `rt_path_bench`

[`src/bench/rt_path_bench.cpp`](../src/bench/rt_path_bench.cpp) measures the highest-priority path with the car parked. No dish or phone is needed:

1. Timer-pulse wake-up at `SCHED_FIFO` 18 with the real 250 ms period (about 10 s), then a 1 ms period for statistics.
2. Pulse hand-off from `SCHED_FIFO` 19 to 18, which is the poller's data-ready path.
3. `MsgSend`/`MsgReply` round trip to a server thread created at priority 10, plus the priority that server actually ran at while serving. That shows client-driven priority inheritance.
4. `open`/`read`/`close` of `/dev/starlink` and `/dev/vehicle`, exactly like the monitor's tick. These rows are skipped if the resource managers aren't running.
5. The same 1 ms wake-up while N busy `SCHED_OTHER` threads at priority 10 load every CPU. It runs first with the measuring thread at `SCHED_OTHER` 10 (baseline), then at `SCHED_FIFO` 18.

Each row prints min / avg / p50 / p99 / p99.9 / max in microseconds and missed deadlines (whole periods with no wake-up). `--json` prints the same as one JSON object. `make` builds it, and `make deploy` and `StartStarPulse.bat` copy it to `/tmp/starpulse`. In the QNX shell, as root, with the services running so the `/dev` rows are filled in:

```sh
cd /tmp/starpulse
./rt_path_bench --samples 2000
./rt_path_bench --samples 2000 --json > /tmp/rt_path_bench.json   # optional machine-readable copy
```

Other flags: `--slow-samples 40` (250 ms samples), `--period-us 1000`, `--load-threads <n>` (default = CPUs), `--skip-slow`, `--skip-load`, `--dev-samples 500`. The whole default run takes about 25 seconds. The load phase deliberately saturates the VM's CPUs at priority 10 for about 4 seconds, so the shell may feel sluggish during that part.

**Be honest about what this shows.** QNX here runs inside a VirtualBox VM on a Windows laptop, and Windows schedules the VM. The bands order work *inside* QNX, and the numbers are QNX-in-VM numbers. They are not a hard real-time guarantee for the laptop. A latency floor near the kernel tick (printed as `ClockPeriod`) is timer granularity, not scheduling delay.

---

## Step 5 — Laptop Wi-Fi relay, web HUD, and Pixel 10 app

### Fast path: the one-click launcher (Windows)

Everything in this step (and the deploy plus tunnel from Steps 2 to 4) is automated by **`scripts\windows\StartStarPulse.bat`**. Join the laptop to the Starlink Wi-Fi, double-click it as your normal user, and it:

1. loads `%USERPROFILE%\qnx800\qnxsdp-env.bat`;
2. checks `192.168.100.1:9200` and tells you to join the Starlink Wi-Fi if the dish does not answer;
3. adds the firewall rules for UDP 9201, TCP 9202 and UDP 9203 and sets the Wi-Fi profile to Private, with one UAC prompt only if something is missing;
4. starts the VM if needed (`VBoxManage startvm --type headless`, found via `VBoxManage list vms`, else `mkqnximage --run` in a new window through `scripts\windows\StarPulseVm.cmd`) and waits for ssh on `192.168.56.101`. If the VM is already running, it does not start it again, it just waits. `StarPulseVm.cmd` calls the SDP env script and `mkqnximage --run` with `call`, so a batch file that returns early cannot skip the next step, and it writes mkqnximage's exit code to a status file. If the VM clearly did not start (mkqnximage ended with an error, the VM window closed with no VM running, no VM process after 2 min, or no ssh after 4 min), the launcher closes the stale VM window and VM processes, starts the VM once more and waits again. Only if that retry fails does it stop with a clear message. While it waits it prints `VM booting... <m:ss> (usually 1-3 min)` about every 15 s;
5. runs `make` and deploys to `/tmp/starpulse` (always after a fresh boot, since `/tmp` is wiped);
6. opens a tunnel window: `ssh -c aes128-ctr -o MACs=hmac-sha2-256 -o ServerAliveInterval=15 -R 9200:192.168.100.1:9200 root@192.168.56.101` running `starlink_rm --interval-ms 500`, `vehicle_rm` and `outage_monitor`, reconnecting if the session drops;
7. opens the relay window (`scripts\laptop_relay.py`, including the phone auto-discovery responder on UDP 9203);
8. waits for `/starlink` to report `"connected":true`, opens <http://127.0.0.1:9202/> and prints the laptop's Starlink Wi-Fi IP. It ends with one green line `READY - start driving` when the dish is LIVE, or with one plain next step if it is not, for example `Dish not found: join the Starlink Wi-Fi, then double-click the launcher again`.

`scripts\windows\StopStarPulse.bat` undoes it and shuts the QNX VM down (a clean `shutdown -b -S system` over ssh, then any leftover VirtualBox / QEMU / mkqnximage window). Pass `-KeepVm` to leave the VM running. The manual commands below remain the fallback and show exactly what the launcher runs.

**VM disk full (`scp` fails in step 5 with `write remote "/tmp/starpulse/...": Failure`).** The QNX VM's `/data` partition is only 63 MB, and `/tmp` is a symlink to `/data/var/tmp`, so its contents survive VM reboots. On Dec 7, 2026 it filled up with a 33 MB `io-sock` crash dump in `/data/var/dumper` plus a 25 MB drive capture (`/tmp/starpulse_drive_capture.jsonl`). Step 5 of the launcher now cleans up before it deploys:
- It copies the drive logs (`/tmp/starpulse_*.jsonl` and the rotated `/tmp/starpulse_drive_capture.jsonl.prev`) to `%USERPROFILE%\starpulse-logs\<yyyyMMdd_HHmmss>\` on the laptop after stopping the QNX services. It then deletes the capture and black box files (`starpulse_drive_capture.jsonl`, its `.prev`, `starpulse_blackbox.jsonl`) on the VM, and only when the laptop copy has the same size. `starpulse_drive_reports.jsonl` is backed up but always kept on the VM, because `outage_monitor` reloads the Drive Reports from it at startup and the laptop dashboard shows them. It only backs up log files that have data (larger than 0 bytes); empty 0 B files are left alone. `starpulse_drive_reports.jsonl` is also skipped when the newest copy under `%USERPROFILE%\starpulse-logs\` already has the same content (same size and same hash). The hash is `md5sum` on the VM if it is there, otherwise `cksum` (both are toybox commands on QNX 8.0), and the laptop computes the same hash for its copy. If the hash check fails or times out, the reports file is backed up. It first checks the log sizes, and stops the QNX services only if at least one log has data. If no log has data, it prints `No new drive logs on the VM; skipping backup.` and does not create a backup folder. It does this only when the services will be (re)started, by a deploy or by step 6 opening the tunnel window. If the tunnel window is already running and no deploy is needed, it leaves the logs alone.
- It lists and deletes crash dumps (`/data/var/dumper/*.core`) and removes old copies of the binaries and their logs from the `/tmp` root (not `/tmp/starpulse`, not `keep_files`).
- It runs `sync` (the QNX6 power-safe filesystem only shows freed space after that) and prints the free space on `/data`, with a warning below 30 MB.
- Every ssh command in the launcher has a time limit: 20 s by default, 60 s for the `sync` free-space check. The `scp` copies (deploy and log backup) have a 2 minute limit. If a command runs past its limit, the launcher stops that ssh or scp process. In the step 5 cleanup it then prints a short warning and continues to the deploy. ssh also uses `ConnectTimeout=5`, `ServerAliveInterval=5` and `ServerAliveCountMax=2`, so a connection that stops answering is dropped.

If the deploy `scp` still fails, the launcher prints the `/data` free space again and says the VM disk is probably full. If the tunnel window is open while a deploy happens, it can reconnect and restart the services about 5 s after they are stopped, so a log could be open again during the backup. In that case the size check keeps the log on the VM.


The VM lives on the VirtualBox host-only network. The phone lives on the Starlink Wi-Fi. `scripts/laptop_relay.py` (Python 3.8+, zero dependencies) sits on the laptop and forwards bytes **unchanged**:

- UDP `0.0.0.0:9201` → `192.168.56.101:9201` (`vehicle_rm`)
- TCP `0.0.0.0:9202` → `192.168.56.101:9202` (`outage_monitor`)

`GET /` and `GET /index.html` are served from `dashboard/index.html` on the laptop so you can `git pull` and refresh the HUD without rebuilding QNX. Every other path (`/starlink`, `/vehicle`, `/events`, `/metrics`, `/health`, `/capture`, `GET`/`POST /reports`) is proxied to the VM. Real Pixel UDP frames and live `/starlink` responses are also appended to `captures/drive_YYYYMMDD_HHMMSS.jsonl` (git-ignored; created on the first real frame; disable with `--no-capture`).

### Firewall (once, from an Administrator `cmd`)

```bat
netsh advfirewall firewall add rule name="StarPulse vehicle UDP 9201" dir=in action=allow protocol=UDP localport=9201
netsh advfirewall firewall add rule name="StarPulse bridge HTTP 9202" dir=in action=allow protocol=TCP localport=9202
netsh advfirewall firewall add rule name="StarPulse discovery UDP 9203" dir=in action=allow protocol=UDP localport=9203
```

If the phone still cannot connect, Windows may be treating the Starlink Wi-Fi as a **Public** network. From the same Administrator prompt: `powershell Set-NetConnectionProfile -InterfaceAlias "Wi-Fi" -NetworkCategory Private` (the launcher does this for you).

### Start the relay and open the HUD

```bat
python scripts\laptop_relay.py --qnx-ip 192.168.56.101
```

The script prints the laptop's Wi-Fi IPv4 address(es) and:

```
Mission Control dashboard (Drive Reports list + detail, Live Telemetry tab): http://127.0.0.1:9202/
```

Open that URL in Chrome. You should see live speed, ping, down/up Mbps, obstruction, packet drop, G-force, GPS sats, `SCHED_FIFO` jitter, sparklines, and the outage log — or `—` / `Awaiting QNX / Starlink` until real data arrives. Traffic stats print every 10 seconds (`--stats-s`).

### Build and run the Pixel 10 companion

In Android Studio: **File → Open…** the `android/` directory, decline any AGP upgrade, pick the Pixel 10, press **Run**. Details and the pinned toolchain (Gradle 8.9, AGP 8.7.3, Kotlin 2.1.21, `compileSdk` 35) are in [`android/README.md`](../android/README.md).

On first launch:

1. Tap **Start Live Streaming** and allow **Precise** location.
2. Leave **QNX bridge host IP** blank: once streaming starts, the app broadcasts `STARPULSE_DISCOVER` on UDP 9203, the relay answers, and the app uses the address the answer came from (the laptop's Starlink Wi-Fi IP, e.g. `192.168.1.241`, never the VirtualBox `192.168.56.1` or Hyper-V `172.x` adapters). **Find laptop on this Wi-Fi** runs the same probe on demand. Typing the IP still works as an override (there is no Save button; the typed IP is saved when the field loses focus, on keyboard Done/Next, and when **Start Live Streaming** is tapped); if that host stops answering, the app looks again.
3. The Camry-style monochrome 0–140 MPH speedometer is driven by real GPS + IMU fusion; it shows `— MPH` / `ACQUIRING GPS FIX` until a GPS speed arrives. The live route trail, the **Signal drops** list (road name, time, metric, duration, obstruction %), and the Hybrid Outage Engine (Gemini Nano on-device in a dead zone, cloud only when online) use the same real frames. Incidents are appended to `filesDir/starpulse_incidents.jsonl`. Every recording is also appended to app-private storage while it runs (saved about every 30 s, as each incident happens, at stop, and whenever the app leaves the screen; last 5 drives kept), so a drive survives losing internet, the laptop closing, or the app being killed: the next launch closes an unfinished drive at its last saved reading. While recording, the full-width **Start Live Streaming** button turns white and reads **Stop And Generate Report**; it is the only way to end the drive, and tapping it stops the recording and generates the report. There is no separate button at the bottom of the screen. When you tap it, it writes the **StarPulse QNX Drive Report** (PDF + JSON) to `Downloads/StarPulse` for that session and POSTs a compact summary to `/reports` on the same bridge host so it appears on the dashboard's Drive Reports list (a failed POST only shows a small note; the PDF and share sheet are never blocked), start to stop: a header line, a route map with numbered pins, then Where, Why this area, All incidents, Next drive recommendations and Candidate Wi-Fi hub sites (see the section below). It prefers QNX `/capture`, `/events` and `/metrics` when reachable and falls back to the phone's session, labeled by source. Road names come from OpenStreetMap Nominatim (1 request/s, cached; `scripts/geocode.py` is the matching laptop helper). Offline, the bridge gets a short `/health` probe (about 2.5 s) before the app falls back to its own log, the map is drawn on a lat/lon grid labeled "Map tiles unavailable offline", and places are shown as coordinates.

### What a real road test looks like

On December 3, 2026 we ran this exact stack in a car with the Mini on the roof rack, the QNX 8.0 VM on the laptop, and the companion app on a Pixel 10. Verified live output:

- Speed up to **53.0 mph**, with the monochrome Camry-style dial tracking GPS.
- Starlink pop ping **20–37 ms**, including stretches at **20–24 ms** and **0.0% drop** at 53 mph.
- Real packet-drop spikes of **10–35%** (the black box is for these, not for a driveway idle).
- Offline / on-device incident logging when the link degraded (dead-zone and online triggers in the Hybrid Outage Engine, plus QNX-side JSONL).

Demo video: https://www.youtube.com/watch?v=ptNX27NccoU

---

## Evidence of QNX 8.0 primitives

A quick-reference for judges and learners. These are Neutrino APIs — not a POSIX subset you could rebuild unchanged on Linux. Line numbers refer to the current source in this repository.

| Primitive | API | File (symbol / line) |
| --- | --- | --- |
| Cycle-accurate timestamps | `ClockCycles()`, `SYSPAGE_ENTRY(qtime)->cycles_per_sec` | `src/common/qnx_timing.hpp` (`now_cycles` L22, `cycles_per_sec` L18); used in `src/bench/jitter_bench.cpp`, `src/vehicle_rm/main.cpp` L231, `src/outage_monitor/main.cpp` L1671 |
| Resource manager: `/dev/starlink` | `dispatch_create`, `iofunc_func_init`, `iofunc_attr_init`, `resmgr_attach`, `dispatch_context_alloc`, `dispatch_block`, `dispatch_handler`, custom `io_read` + `MsgReply` + `_RESMGR_NOREPLY` | `src/starlink_rm/main.cpp` `dispatch_create` L379, `iofunc_func_init` L389, `iofunc_attr_init` L395, `resmgr_attach` L398, `dispatch_context_alloc` L408, `dispatch_block` L430, `dispatch_handler` L436, `io_read` L306 |
| Resource manager: `/dev/vehicle` | Same attach pattern on `/dev/vehicle`, plus a UDP ingest thread | `src/vehicle_rm/main.cpp` `dispatch_create` L593, `iofunc_func_init` L598, `iofunc_attr_init` L603, `resmgr_attach` L607, `dispatch_context_alloc` L609, `dispatch_block` L630, `dispatch_handler` L635, `io_read` L499 |
| Native IPC | `ChannelCreate`, `ConnectAttach(..., _NTO_SIDE_CHANNEL, ...)`, `MsgSend`, `MsgReceive`, `MsgReply`, `ConnectDetach`, `ChannelDestroy`; custom types above `_IO_MAX` | `src/bench/jitter_bench.cpp` L144, L151, L74, L92, L219; types in `src/common/ipc_protocol.hpp` L19–L25 |
| Real-time scheduling | `SCHED_FIFO`, `PTHREAD_EXPLICIT_SCHED`, `pthread_setschedparam` (in `jitter_bench`); QNX-native `SchedSet()` / `SchedGet()` (`sched_curpriority`) and explicit-sched thread creation for the 20 / 19 / 18 / 12 / 10 bands | `src/bench/jitter_bench.cpp`; `src/common/rt_sched.hpp` (`set_self`, `self_sched`, `create_thread`); `src/vehicle_rm/main.cpp` (`udp_main`), `src/starlink_rm/main.cpp` (`poller_main`), `src/outage_monitor/main.cpp` (`main`, `writer_main`) |
| Priority inheritance | `PTHREAD_PRIO_INHERIT` mutexes; channels without `_NTO_CHF_FIXED_PRIORITY` (client-driven inheritance for `/dev/starlink` and `/dev/vehicle`) | `src/common/rt_sched.hpp` (`init_pi_mutex`); `src/bench/rt_path_bench.cpp` (`rtt_server` measures it) |
| Named channel + pulses | `name_attach`, `name_open`, `MsgSendPulse` (`kPulseDishSampleReady`), `MsgReceive` + `_IO_CONNECT` reply, `_PULSE_CODE_DISCONNECT`, `TimerTimeout` | `src/outage_monitor/main.cpp` (`main` loop), `src/starlink_rm/main.cpp` (`notify_monitor`), `src/common/ipc_protocol.hpp`, `src/bench/rt_path_bench.cpp` |
| Timer pulses | `SIGEV_PULSE_INIT`, `timer_create(CLOCK_MONOTONIC)`, `timer_settime`, `MsgReceive` (`outage_monitor` loop, L1632) / `MsgReceivePulse` (`rt_path_bench` timer tests), `ClockPeriod`; pulse codes from `_PULSE_CODE_MINAVAIL` (`kPulseHeartbeat`, `kPulseDishSampleReady`) | `src/outage_monitor/main.cpp` (`main`); `src/bench/rt_path_bench.cpp` (`timer_pulse_test`); `src/common/ipc_protocol.hpp` |
| Memory locking | `mlockall()` with `MCL_CURRENT` and `MCL_FUTURE` (non-fatal; QNX SDP 8.0 documents it as a no-op because all memory is already locked) | `src/outage_monitor/main.cpp` `mlockall` L1552 |
| Bounded device reads | `TimerTimeout(CLOCK_MONOTONIC, ...)` with `_NTO_TIMEOUT_SEND` + `_NTO_TIMEOUT_REPLY` and `SIGEV_UNBLOCK_INIT`, 50 ms per device `read()` | `src/outage_monitor/main.cpp` `kDeviceReadTimeoutNs` L155, `arm_device_timeout` L284, `read` L306 |
| System logging | `slog2_register`, `slog2c` (link `-lslog2`) | `src/outage_monitor/main.cpp` `slog2_register` L172, `slog2c` L192 |
| io-sock networking | `getaddrinfo`, non-blocking `connect` + `poll`, `TCP_NODELAY`, hand-written HTTP/2 + HPACK + gRPC / protobuf (link `-lsocket`) | `src/starlink_rm/starlink_grpc.cpp`, `src/starlink_rm/proto_wire.hpp` |

Toolchain, again: `q++ -Vgcc_ntox86_64 -std=gnu++17 -D_QNX_SOURCE`. See the [`Makefile`](../Makefile).

---

## Real-world troubleshooting (gotchas we actually hit)

**1. QNX SSH cipher negotiation (Windows OpenSSH ↔ QNX 8.0 `sshd`).**
A plain `ssh root@192.168.56.101` failed to agree on a cipher/MAC. The flags that work, and that `make deploy` already passes, are `-c aes128-ctr -o MACs=hmac-sha2-256`. We first tried `-m hmac-sha2-256`; Windows `scp` rejects `-m`, which is why the `Makefile` uses `-o MACs=...` (`SSH_OPTS`). Keep those flags on the reverse tunnel too.

**2. Starlink Mini firmware `2026.11.12.mr91205` / `2026.11.22.cr91938.1` — nested JSON and a missing 12-wedge array.**
Live `DishGetStatusResponse` on current Mini firmware nests `obstruction` and `gps`, and treats the old 12-element `wedge_fraction_obstructed` / `wedge_abs_fraction_obstructed` fields as reserved. If you assume a flat document or always-present wedges, a naive parser will miss nested `currently_obstructed` and may invent an empty 12-wedge map. `starlink_rm` skips unknown protobuf fields, omits wedges when the dish doesn't send them, and `outage_monitor`'s `GET /starlink` copies the nested obstruction/GPS fields to the top level for the app. Do not invent twelve zeros.

**3. Windows Firewall swallowing UDP `:9201`.**
`vehicle_rm` will sit in `awaiting_pixel_telemetry` forever, and `laptop_relay.py` will show `udp rx=0`, if the inbound UDP 9201 (or TCP 9202) rule isn't present. Add the two `netsh advfirewall` rules in Step 5 from an **Administrator** prompt, then confirm the Pixel host IP is the laptop's *Wi-Fi* IPv4, not `192.168.56.101` (the phone cannot reach the host-only adapter).

**4a. Android 17: Chrome cannot open `http://<laptop-ip>:9202/` (`ERR_TOO_MANY_RETRIES` or `ERR_LOCAL_NETWORK_PERMISSION_MISSING`).**
Android 17 puts local-network access behind a runtime permission that shows up as **Nearby devices**. Chrome on the phone needs it to open the dashboard by its LAN IP: **Settings → Apps → Chrome → Permissions → Nearby devices → Allow**. If it already says Allow and still fails, switch it to Don't allow and back to Allow (a known Chrome issue on Android 17). The StarPulse app targets SDK 35, and Android currently grants such apps local-network access implicitly, so the app should not need the toggle. If a future build targets SDK 37 or later, it will have to request `ACCESS_LOCAL_NETWORK`, and you would allow **Nearby devices** for StarPulse too.

**4b. "App not installed" when updating the phone app.**
Debug APKs used to be signed with each computer's own `~/.android/debug.keystore`, so an APK built on another machine could not install over the old one. The project now signs debug builds with the shared, public debug key in `android/keystore/` (see its README). Uninstall the old app **once**, then every later debug APK installs over the top.

**5. Keep the car engine running when the Mini is on a 12 V outlet.**
The Starlink Mini only draws on the order of tens of watts, well under a typical 120 W socket, but a key-off 12 V rail sits near ~12.2 V and sags down a long cable. With the engine running, the alternator holds roughly **13.8–14.4 V**, which is what kept our Mini from browning out and rebooting the dish mid-drive. Unplug unused USB ports on a multi-output 12 V adapter so the dish gets a clean budget, and unplug the car adapter before you pull the DC connector out of the dish.

---

That's the whole path: measure IPC, mount `/dev/starlink`, mount `/dev/vehicle`, fire a timer pulse, and read a black box that only tells the truth. If something in this guide disagrees with the source, trust the source and please send a fix — this is a living repo, and reproducibility is the point.

MIT © 2026 Kevin Pinard. See [LICENSE](../LICENSE).
### Drive Report: weak spots, hub sites and the engineer export

The report has five sections after one header line (date, time range, distance, incidents, "Based on N drives") and a map with numbered pins:

1. **Where**: the top 3 weak spots, numbered like the map pins, each with place name + lat/long (5 decimals), local time, class and a confidence label (`1 drive, low confidence`, `1 of N drives, not repeated yet`, `N drives, repeated`).
2. **Why this area**: one plain sentence per spot built only from the feed (incident density by time for a one-drive burst, by distance across drives; worst metric with peak and duration; ping; obstruction; dish cause), plus the score math on one line.
3. **All incidents**: every threshold crossing in the whole ride feed (every tick of the 250 ms QNX capture when present, else every phone sample), chronological. Nothing is dropped by a cap; the phone PDF shows the first 40 and says how many more are in the engineer download.
4. **Next drive recommendations**: a nearest-neighbour re-drive order through the clear-sky spots at a different time of day; low-confidence spots; tree/overpass drops called out as lower priority; a clean reference stretch. With one drive the first item is always "re-drive the same route at a different time of day". The old straight-line "continue N mi past the end" suggestion is gone.
5. **Candidate Wi-Fi hub sites**: see below.

**GPS jump filter.** Before distance, route drawing, drop placement and clustering, a fix is dropped when it implies more than 100 mph from the last accepted fix (moves under 150 m are never flagged). Three consistent fixes in a row re-anchor the filter, so a bad cold-start fix is the one removed.

**Incident class.** Each incident is `clear_sky` (likely network side), `obstruction` (likely trees/overpass) or `unknown`. The dish's own outage cause from `/dev/starlink` (`outage.cause` / `state`, carried in the QNX capture) is used first: `OBSTRUCTED` means obstruction; `NO_SCHEDULE`, `NO_SATS`, `NO_DOWNLINK`, `NO_PINGS`, `SEARCHING`, `SKY_SEARCH` mean network side. Otherwise the measured obstruction during the incident decides (≥ 5 % or `currently_obstructed` = obstruction). With no sky reading it stays `unknown`. The phone session log carries no dish cause, so past drives use measured obstruction only.

**Hotspot risk score from clustered incidents.** This is rule-based, not AI and not a trained model. Incidents from every drive saved on the phone (the last 5) are clustered with DBSCAN (haversine distance, eps 200 m, minPts 1, so a single incident still forms a spot).

```
incident points = severity × sky weight × min(1 + seconds/10, 4)
  severity:   link lost 4, packet loss 3, ping ≥ 150 ms 2, sky view blocked 1
  sky weight: clear sky 1.0, not measured 0.6, trees/overpass 0.3
recurrence  = (0.5 + 0.5 × drives hit / drives that passed within 200 m)
            × (1 + 0.5 × (drives hit − 1)) × (1 + 0.25 × (times of day hit − 1))
risk score  = sum of incident points × recurrence
```

Ranking puts clear-sky clusters first, then not-measured ones, then clusters that are mostly trees/overpass (tree share > 50 %). Score breaks ties inside each group. With one or two drives the numbers are thin, so the report says "Based on N drives" and labels confidence. It never implies statistical certainty from one drive.

**Candidate Wi-Fi hub sites (suitability model).** This is separate from the outage clustering. Every GPS-tagged tick with a dish reading, from every saved drive, lands in a fixed ~400 m lat/lon grid cell, so cells from different drives line up. A sample is clean when the link is up, ping < 100 ms, loss < 5 % and obstruction < 2 %.

```
suitability = Wilson lower bound (95 %) on clean samples / samples × min(1, drives / 3)
```

Cells with ≥ 10 samples, a bound ≥ 0.8 and no incident merge with their 8 neighbours into zones. A zone is a **candidate** only with 2+ distinct drives and suitability ≥ 0.5. Otherwise the section says "Not enough data yet: based on N drive(s)" and lists up to 3 provisional stretches to re-drive. The intro reads: sites where a Starlink receiver *could* host free public Wi-Fi when switched on during a declared state of emergency, or for rural areas with slow internet. The county comes from the reverse geocode when available, otherwise it is omitted. This measures only where a dish held a clean link. It is not a Starlink service, and the data does not steer satellites. *Future work, not implemented:* weigh candidates by demand, e.g. the FCC National Broadband Map and rural need.

**Engineer export.** The dashboard's **Download for engineers** buttons build CSV and GeoJSON in the browser from the stored report JSON, one row/feature per incident: drive id, UTC ISO time, local time, lat, lon, place, duration_s, metric, peak value, packet loss, ping, obstruction, speed (phone GPS), heading (from the GPS fixes either side), sky class and its basis, dish outage cause (only when the QNX capture carried one), cluster id and cluster risk score. The GeoJSON adds `weak_spots` and `hub_zones` layers. Reports posted before this change still render in their original layout.

