# StarPulse QNX

**Drive-tested Starlink coverage logger that pins every signal drop to the road on a deterministic 250 ms QNX 8.0 tick.**

**Demo video:** https://youtu.be/ii8VHKLe3Oo

**Android app (APK):** [StarPulse-QNX.apk](https://github.com/whatsgooglyKP/starpulse-qnx/releases/download/v1.0/StarPulse-QNX.apk) from the [v1.0 release](https://github.com/whatsgooglyKP/starpulse-qnx/releases/tag/v1.0). Runs offline without the dish or the QNX VM.

> **Note:** the video was recorded before a final UI change. In it, "Stop and Generate Report" is a separate bar at the bottom of the app. In the current app (commit 6af5907, Dec 14) it is one full-width button at the top: it reads "Start Live Streaming", and while a drive is recording the same button turns into "Stop And Generate Report". There is no stop-only control, so every drive ends with its report.

[Codelab / tutorial](docs/CODELAB.md) · [Evidence of QNX Use](#evidence-of-qnx-use) · [Real-time priority bands](#real-time-priority-bands) · [Dropout analysis](docs/DROPOUTS.md)

| Headline result | Measured / designed | Where it's documented |
| --- | --- | --- |
| QNX native IPC round trip (`MsgSend` / `MsgReceive` / `MsgReply`, `jitter_bench`, 10,000 samples), Dec 14, 2026 | **p50 1.810 µs, p95 3.564 µs** (Dec 14 demo-video run: p50 3.542 µs, p95 3.774 µs; earlier Dec 2 run: p50 3.591 µs, p95 4.391 µs) | [Benchmark results](docs/results/README.md), [Codelab: verified numbers](docs/CODELAB.md#step-1--verify-deterministic-qnx-ipc-jitter_bench) |
| Dish poll → QNX black-box incident delay, tested on multiple real-time drives with the dish mounted to the roof of my car (Dec 5 and Dec 7) | median **122–221 ms** per recording; **every merged quality-drop run flagged** | [DROPOUTS.md §8.4](docs/DROPOUTS.md#84-detection-delay-previously-not-measured) |
| Real-time services | three QNX services at `SCHED_FIFO` priorities 18–20: `vehicle_rm` 20 (`/dev/vehicle`), `starlink_rm` 19 (`/dev/starlink`), `outage_monitor` 18 (250 ms timer pulse) | [Real-time priority bands](#real-time-priority-bands) |

**Benchmark run, Dec 14, 2026.** Measured Dec 14, 2026, parked, QNX SDP 8.0 (GA8.0.6) x86_64 in a VirtualBox VM on a Windows laptop (VirtualBox/Windows schedules the VM). Not drive data. Raw output and caveats: [docs/results/](docs/results/README.md).

| Measurement | Result |
| --- | --- |
| `jitter_bench` IPC round trip, 10,000 samples | p50 **1.810 µs**, p95 **3.564 µs**, p99 118.766 µs, max 647.353 µs |
| `jitter_bench` IPC round trip, 10,000 samples, demo-video run (transcribed from the screen capture) | min 1.809 µs, p50 3.542 µs, p95 3.774 µs, p99 123.680 µs, max 1056.294 µs |
| `rt_path_bench` `MsgSend`/`MsgReply` round trip, 2,000 samples | p50 1.49 µs, p99 31.88 µs |
| `rt_path_bench` pulse hand-off `SCHED_FIFO` 19 → 18, 2,000 samples | p50 24.49 µs |
| `rt_path_bench` 250 ms timer pulse, 40 samples | p50 2299.6 µs, p99 46600.1 µs, max 63534.7 µs, missed 0 |
| `outage_monitor --ticks 40` tick jitter | p50 1056 µs, p95 4869 µs, max 24260 µs, pulses missed 0 |

Priority inheritance: `rt_path_bench` created its server thread at priority 10, and the server ran at priority 18 while serving the priority-18 client. The p99/max tails come mainly from host and VM scheduling.

The 122–221 ms detection delay is end-to-end pipeline latency (the dish poll interval plus the 250 ms monitor tick), not RTOS scheduling jitter.

**About the "SCHED_FIFO JITTER" pill in the dashboard:** it shows real 250 ms tick jitter measured by `outage_monitor` (`|interval − 250 ms|`, recorded as `tick_jitter_us` and reported by `/metrics` as p50 and max jitter) while QNX runs inside a VirtualBox VM on a Windows laptop. We attribute its maximum mainly to host and VM scheduling, which is expected in a VM, rather than to bare-metal QNX; running on a bare-metal target would be the next step.

**Why a deterministic RTOS:** `outage_monitor` reads the dish (`/dev/starlink`) and the phone's GPS (`/dev/vehicle`) on the same 250 ms `SCHED_FIFO` priority-18 tick. At 60 mph a car covers about 6.7 m per tick, so a late or jittery tick puts a drop on the wrong stretch of road.

QNX SDP 8.0 (GA8.0.6 install) runs as a QNX 8.0 x86_64 target in a VirtualBox VM on a Windows laptop. GPS and speed come from the Pixel 10. The car and the dish do not run QNX.

![Dec 7, 2026 night drive: timeline of the QNX capture and phone report, showing dish live at QNX, Pixel telemetry, quality drops and phone sessions. No map and no coordinates.](docs/figures/dropouts_dec7_night_timeline.svg)

## Architecture

```mermaid
flowchart LR
  Dish["Starlink Mini<br/>gRPC 192.168.100.1:9200"] -->|"ssh -R 9200"| SRM["starlink_rm<br/>/dev/starlink"]
  Pixel["Pixel 10 GPS / IMU<br/>UDP 10 Hz"] -->|"laptop_relay.py :9201"| VRM["vehicle_rm<br/>/dev/vehicle"]
  SRM -->|"open/read = MsgSend"| OM["outage_monitor<br/>SCHED_FIFO 18, 250 ms timer pulse"]
  VRM -->|"open/read = MsgSend"| OM
  OM --> BB["Black box<br/>/tmp/starpulse_blackbox.jsonl"]
  OM --> SL["slogger2"]
  OM -->|"HTTP :9202 /starlink /vehicle /events /metrics"| Relay["laptop_relay.py :9202"]
  Relay --> App["Pixel 10 app / browser HUD"]
```

`outage_monitor` reads the two resource managers with `open`/`read`/`close`. On QNX each of those reads is an `_IO_READ` message, which is a `MsgSend` under the hood, and the resource manager's dispatch thread runs it at the reader's priority. `jitter_bench` calls `MsgSend` directly for its IPC round-trip measurement. The loop itself blocks in `MsgReceive()`, which receives both the 250 ms timer pulses and `starlink_rm`'s data-ready pulses.

| Component | Path / policy | Role |
| --- | --- | --- |
| `starlink_rm` | `/dev/starlink` | QNX resource manager. A poller thread calls the dish's local gRPC API (`SpaceX.API.Device.Device/Handle`, `get_status`) over a zero-dependency C++17 HTTP/2 (h2c) + protobuf client and publishes live JSON. Reports `awaiting_live_dish` whenever the dish is unreachable. |
| `vehicle_rm` | `/dev/vehicle` | QNX resource manager. A UDP thread on `0.0.0.0:9201` ingests the Pixel 10's live 10 Hz GPS / IMU JSON frames, validates them, stamps the QNX receive time (`CLOCK_REALTIME`, `CLOCK_MONOTONIC`, `ClockCycles()`), and publishes the latest frame. Reports `awaiting_pixel_telemetry` before the first frame and `stale_pixel_telemetry` after 5 s of silence. |
| `outage_monitor` | `SCHED_FIFO` 18 | Real-time loop driven by a 250 ms `timer_create` + `SIGEV_PULSE` on a native channel (`MsgReceive()`, `src/outage_monitor/main.cpp` L1632). On every tick it reads both resource managers with `open`/`read`/`close` (each read is an `_IO_READ` message, i.e. `MsgSend` under the hood), measures `ClockCycles()` jitter, detects outages and road shocks, writes a fused JSONL black box plus `slogger2`, and serves an HTTP/1.1 JSON bridge on `:9202`. |
| `scripts/laptop_relay.py` | Windows laptop | A zero-dependency relay. It forwards the Pixel's UDP `:9201` and HTTP `:9202` traffic from Wi-Fi to the VirtualBox host-only VM. |
| `watchdog_d` | pulse heartbeats | Planned: restarts a killed service in milliseconds. |
| Phase 2 companion | Pixel 10 + Gemini Nano | Offline, on-device incident summaries — decoupled from the real-time path. |

`starlink_rm` has been verified live on a QNX 8.0 x86_64 target (QNX SDP 8.0, GA8.0.6 install, VirtualBox VM) with a real Starlink Mini (`mini1_panda_prod2`, firmware `2026.11.12.mr91205`). `vehicle_rm` and `outage_monitor` complete the dish → QNX → Pixel loop.

## Overview

A drive-tested **Starlink coverage logger** for the **QNX Global Hackathon 2026** — Automotive & Mobility track.

StarPulse QNX runs a C++17 microkernel stack on **QNX SDP 8.0** that fuses live **Starlink Mini** dish diagnostics with a phone's GPS and motion sensors (tested with a Pixel 10 in a car). On every trip the driver sees speed and connection quality live, and every signal drop or degradation is pinned to the place and time it happened. No synthetic, mock, or seed telemetry — every number comes from live hardware or a later replay of a real capture.

## What it's for

- **During a drive:** live speed, ping, packet loss, obstruction and link state, plus a running list of **signal drops** (road name, time, which metric went out, up or down, how long, obstruction %).
- **After a drive:** one tap on **Generate Report** builds a one-to-two-page **StarPulse QNX Drive Report** (PDF + JSON) for that recording, start to stop: a header line and a route map with numbered pins, then five sections: **Where** (top weak spots from incidents clustered across every saved drive), **Why this area**, **All incidents**, **Next drive recommendations** and **Candidate Wi-Fi hub sites**. Every sentence is built by rules from measured values, and each score shows its math (see [Drive Report: weak spots, hub sites and the engineer export](#drive-report-weak-spots-hub-sites-and-the-engineer-export)).
- **Over many drives:** the drop records add up to ground-truth data on where mobile Starlink struggles. A working connection matters most in a storm or an emergency. The idea we'd like to put to Starlink / SpaceX is to use data like this to choose candidate sites for pre-placed emergency-access points. That is a **proposal only** — the app does not claim any such service exists, and drive data cannot steer satellites; it can only show where drops cluster.

**Why QNX:** `outage_monitor` reads the dish (`/dev/starlink`) and the phone's GPS (`/dev/vehicle`) on the same 250 ms `SCHED_FIFO` priority-18 tick. At 60 mph a car covers about 6.7 m per tick, so a late or jittery tick puts a drop on the wrong stretch of road. `/metrics` reports the scheduling jitter and the GPS-to-dish sample gap (`gps_dish_skew`) so you can check the pins instead of trusting them.

Road names come from OpenStreetMap Nominatim (max 1 request/s, identifying User-Agent, local cache, drop and segment points only), and report maps use OpenStreetMap tiles with a disk cache. Map data © OpenStreetMap contributors. The Florida inset outline is from Natural Earth (public domain).

## Codelab / Tutorial

New to QNX resource managers, or reviewing this entry for the [QNX Global Hackathon](https://qnx.devpost.com/) **Best Codelab / Tutorial** prize? Walk the whole stack in about 30–45 minutes, with every command and number taken from this repo and a real QNX 8.0 target:

**[Build a Deterministic Vehicle Satellite Black Box on QNX 8.0 (`StarPulse QNX`)](docs/CODELAB.md)**

The guide covers `jitter_bench`, `/dev/starlink`, `/dev/vehicle`, the `SCHED_FIFO` outage monitor, the laptop relay, and the Pixel 10 companion — including the gotchas we actually hit on the road.

### Hardware for the live drive demo

To repeat the live drive demo, you need:

- **A Starlink Mini (current generation) dish**, with an active service plan that allows use while moving. The dish used for this project is a first-generation Mini (it reports hardware version `mini1_panda_prod2`). Its Wi-Fi router is built into the dish, and the laptop and phone join that Wi-Fi. The dish answers status requests at `192.168.100.1:9200`.
- **A car mount for the dish**, to hold it on the roof with a clear view of the sky.
- **A power adapter or cable whose dish end fits the Starlink Mini's power port.** The current Starlink Mini takes power through a DC barrel jack, rated **12–48 V DC, 60 W** (average draw 25–40 W), and the kit includes a DC power cable and an AC power supply. To power it over USB-C instead, use Starlink's USB-C to Barrel Jack Cable Accessory with a **100 W USB Power Delivery (PD) source at 20 V / 5 A minimum**. (The newer Starlink Mini 2, announced in November 2026, uses USB-C at 60 W instead of the barrel jack.) Power figures: [Starlink Mini specifications](https://starlink.com/specifications?spec=5) and [How can I power my Starlink Mini?](https://starlink.com/support/article/a7fe6525-5356-a837-48e6-33df176cdbc5).
- **An Android phone** (a Google Pixel 10 was used). The StarPulse app needs Android 10 (API 29) or newer, GPS and motion sensors, and Precise location permission. On-device Gemini Nano is optional: if it isn't available, the app labels its summaries as an on-device template.
- **A Windows laptop running the QNX 8.0 VM** (QNX SDP 8.0, VirtualBox, Python 3). QNX 8.0 runs only inside the VirtualBox VM on the laptop; the car and the dish do not run QNX.

**No dish? Run the QNX part without hardware.** This repository has no replay or simulation mode that feeds a recorded drive back into QNX, and the real drive captures are not published (they are git-ignored because they contain real locations). You can still build and run the QNX 8.0 stack in the VirtualBox VM and measure its real-time behavior: `jitter_bench` and `rt_path_bench` need no dish or phone (see [Static benchmark: `rt_path_bench`](#static-benchmark-rt_path_bench)). With no dish connected, `starlink_rm` publishes `{"connected":false,"status":"awaiting_live_dish",...}` instead of any placeholder data, and `vehicle_rm` reports `awaiting_pixel_telemetry` until the phone sends frames.

## Build & run (QNX SDP 8.0 + VirtualBox on Windows)

### Quick start: one double-click (Windows laptop)

Once the SDP, the VM (`mkqnximage`), VirtualBox, Python 3 and this repo are set up, a drive needs no typed commands:

1. Join the laptop to the **Starlink Wi-Fi** (the dish only answers once the laptop is on it).
2. Double-click **`scripts\windows\StartStarPulse.bat`** as your normal user. It loads `qnxsdp-env.bat`, checks the dish at `192.168.100.1:9200`, adds the firewall rules for UDP 9201 / TCP 9202 / UDP 9203 and marks the Wi-Fi Private (one UAC prompt, only if something is missing), starts the QNX VM if needed (`VBoxManage startvm --type headless`, else `mkqnximage --run` through `scripts\windows\StarPulseVm.cmd`), waits for ssh (printing `VM booting... <m:ss>` about every 15 s; if the VM did not start, it restarts it once by itself), builds and deploys (always after a fresh VM boot, because `/tmp` is wiped), opens a **tunnel window** that runs `starlink_rm`, `vehicle_rm` and `outage_monitor` and reconnects by itself, opens a **relay window**, waits for the dish to go LIVE, opens <http://127.0.0.1:9202/> and prints the laptop's Starlink Wi-Fi IP. It ends with one green line `READY - start driving` when the dish is LIVE, or with one plain next step if it is not (for example `Dish not found: join the Starlink Wi-Fi, then double-click the launcher again`).
3. On the phone (same Wi-Fi), open StarPulse and tap **Start Live Streaming**. Leave the host field blank: the app finds the laptop by UDP broadcast on port 9203. Typing the IP still works as an override.
4. Afterwards, **`scripts\windows\StopStarPulse.bat`** closes everything: the relay, the tunnel, the QNX services, and the QNX VM. Pass `-KeepVm` to leave the VM running.

Paths default to `%USERPROFILE%\qnx800`, `%USERPROFILE%\qnx-vm` and `192.168.56.101`; override with e.g. `StartStarPulse.bat -SdpDir D:\qnx800 -VmDir D:\qnx-vm`. The manual steps below are the fallback and show what the launcher does.

**VM disk full (`scp` fails in step 5 with `write remote "/tmp/starpulse/...": Failure`).** The QNX VM's `/data` partition is only 63 MB, and `/tmp` is a symlink to `/data/var/tmp`, so its contents survive VM reboots. On Dec 7, 2026 it filled up with a 33 MB `io-sock` crash dump in `/data/var/dumper` plus a 25 MB drive capture (`/tmp/starpulse_drive_capture.jsonl`). Step 5 of the launcher now cleans up before it deploys:
- It copies the drive logs (`/tmp/starpulse_*.jsonl` and the rotated `/tmp/starpulse_drive_capture.jsonl.prev`) to `%USERPROFILE%\starpulse-logs\<yyyyMMdd_HHmmss>\` on the laptop after stopping the QNX services. It then deletes the capture and black box files (`starpulse_drive_capture.jsonl`, its `.prev`, `starpulse_blackbox.jsonl`) on the VM, and only when the laptop copy has the same size. `starpulse_drive_reports.jsonl` is backed up but always kept on the VM, because `outage_monitor` reloads the Drive Reports from it at startup and the laptop dashboard shows them. It only backs up log files that have data (larger than 0 bytes); empty 0 B files are left alone. `starpulse_drive_reports.jsonl` is also skipped when the newest copy under `%USERPROFILE%\starpulse-logs\` already has the same content (same size and same hash). The hash is `md5sum` on the VM if it is there, otherwise `cksum` (both are toybox commands on QNX 8.0), and the laptop computes the same hash for its copy. If the hash check fails or times out, the reports file is backed up. It first checks the log sizes, and stops the QNX services only if at least one log has data. If no log has data, it prints `No new drive logs on the VM; skipping backup.` and does not create a backup folder. It does this only when the services will be (re)started, by a deploy or by step 6 opening the tunnel window. If the tunnel window is already running and no deploy is needed, it leaves the logs alone.
- It lists and deletes crash dumps (`/data/var/dumper/*.core`) and removes old copies of the binaries and their logs from the `/tmp` root (not `/tmp/starpulse`, not `keep_files`).
- It runs `sync` (the QNX6 power-safe filesystem only shows freed space after that) and prints the free space on `/data`, with a warning below 30 MB.
- Every ssh command in the launcher has a time limit: 20 s by default, 60 s for the `sync` free-space check. The `scp` copies (deploy and log backup) have a 2 minute limit. If a command runs past its limit, the launcher stops that ssh or scp process. In the step 5 cleanup it then prints a short warning and continues to the deploy. ssh also uses `ConnectTimeout=5`, `ServerAliveInterval=5` and `ServerAliveCountMax=2`, so a connection that stops answering is dropped.

If the deploy `scp` still fails, the launcher prints the `/data` free space again and says the VM disk is probably full. If the tunnel window is open while a deploy happens, it can reconnect and restart the services about 5 s after they are stopped, so a log could be open again during the backup. In that case the size check keeps the log on the VM.

### Manual steps (fallback)

### 1. Load the SDP and boot a QNX 8.0 VM

Install [VirtualBox](https://www.virtualbox.org/) and make sure `VBoxManage` is on your `PATH` (default: `C:\Program Files\Oracle\VirtualBox`).

Open **Command Prompt (`cmd`)** and load the SDP environment (adjust the path if you installed it elsewhere):

```bat
%USERPROFILE%\qnx800\qnxsdp-env.bat
q++ -V
```

You should see the QNX 8.0 compiler targets, including `gcc_ntox86_64`.

Build and boot the x86_64 VirtualBox image:

```bat
mkdir %USERPROFILE%\qnx-vm && cd /d %USERPROFILE%\qnx-vm
mkqnximage --type=vbox --arch=x86_64 --build
mkqnximage --run
```

In a second `cmd` window, load the SDP again, then:

```bat
%USERPROFILE%\qnx800\qnxsdp-env.bat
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
- `bin/vehicle_rm` — resource manager for `/dev/vehicle` (Pixel 10 UDP ingest)
- `bin/outage_monitor` — real-time outage detector, black box, and HTTP bridge (links `-lslog2`; use `make SLOG2=0` to drop slogger2)
- `bin/jitter_bench` — `SCHED_FIFO` IPC + wakeup-jitter benchmark
- `bin/rt_path_bench` — static benchmark of the real-time path: timer-pulse wake-up, pulse hand-off, `MsgSend` with priority inheritance, `/dev` reads, and `SCHED_FIFO` vs `SCHED_OTHER` under load (see [Real-time priority bands](#real-time-priority-bands))

### 3. Copy to the VM and run

```bat
make deploy QNX_IP=<address from mkqnximage --getip>
ssh qnxuser@<that-ip>
```

On the QNX target (root is required to attach `/dev/starlink` and to run `SCHED_FIFO`):

```sh
cd /tmp/starpulse
on -u root ./jitter_bench
./rt_path_bench --samples 2000              # real-time path latency/jitter table
./starlink_rm --once                       # one live poll, JSON to stdout (exit 0 = live)
on -u root ./starlink_rm --interval-ms 500 &
cat /dev/starlink
```

`starlink_rm` flags: `--host <ip>` (default `127.0.0.1`), `--port <port>` (default `9200`), `--interval-ms <ms>` (default `500`), `--once`, `--prio <n>` (poller `SCHED_FIFO`, default `19`), `--pulse-prio <n>` (data-ready pulse, default `18`), `--no-notify`.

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

## `vehicle_rm` — `/dev/vehicle`

```sh
on -u root ./vehicle_rm &                # mounts /dev/vehicle, UDP 0.0.0.0:9201
./vehicle_rm --once --timeout-ms 10000   # wait for one real Pixel frame, print it (no mount)
cat /dev/vehicle
```

Flags: `--port <udp>` (default `9201`), `--stale-ms <ms>` (default `5000`), `--once`, `--timeout-ms <ms>`, `--mirror <file>` (also writes the document to a file).

Each datagram must be a single JSON object. The Pixel app sends the compact keys `seq`, `t_ms`, `mono_ns`, `fix`, `prov`, `lat`, `lon`, `spd_mps`, `spd_mph`, `brg_deg`, `alt_m`, `acc_m`, `fix_utc_ms`, `fix_age_ms`, `g`, `g_lon`, `g_lat`, `pitch_deg`, `roll_deg`, `yaw_deg`, and `yaw_rate_dps`. Friendly aliases such as `speed_mph`, `accel_g`, and `timestamp_ms` are also accepted. Values are copied verbatim into stable names (`speed_mph`, `accel_g`, `bearing_deg`, ...), and anything the phone didn't send is `null`. Each frame also gets `received_at_unix_ms`, `rx_clock_cycles`, `age_ms`, `packets_rx`, `packets_rejected`, `seq_gaps`, `rx_hz_1s`, and `g_peak_1s`, which is the peak of the real `g` values over the last second.

| State | `/dev/vehicle` |
| --- | --- |
| No frame yet | `{"connected":false,"status":"awaiting_pixel_telemetry","port":9201}` |
| No frame for more than 5 s | `{"connected":false,"status":"stale_pixel_telemetry",...,"last_frame":{...}}` |
| Live | `{"connected":true,"status":"live",...}` |

## `outage_monitor` — real-time detector, black box, HTTP bridge

```sh
on -u root ./outage_monitor &   # SCHED_FIFO 18, 250 ms pulse, HTTP :9202
```

Flags: `--http-port` (`9202`), `--log` (`/tmp/starpulse_blackbox.jsonl`), `--period-ms` (`250`), `--prio` (`18`), `--starlink` / `--vehicle` (document paths), `--shock-g` (`1.65`), `--shock-min-mph` (`3`, `0` = any speed), `--ticks <n>` (exit after n ticks and print metrics).

The loop thread is set to `SCHED_FIFO` 18 with `SchedSet()`. It calls `name_attach("starpulse_monitor")` (falling back to `ChannelCreate(0)`), then `ConnectAttach(_NTO_SIDE_CHANNEL)`, `SIGEV_PULSE_INIT` (priority 18), `timer_create(CLOCK_MONOTONIC)`, and `timer_settime` (250 ms), and then blocks in `MsgReceive()`. `starlink_rm`'s data-ready pulses arrive on the same channel and are timed, but only the timer pulse runs a tick. Black-box and capture writes go to a `SCHED_FIFO` 12 writer thread, so disk I/O never runs on the loop (see [Real-time priority bands](#real-time-priority-bands)). On every pulse it stamps `ClockCycles()` and reads `/dev/starlink` and `/dev/vehicle` with `open`/`read`/`close`. Each of those reads is an `_IO_READ` message to the resource manager. It then records tick jitter (`|interval − 250 ms|`) and the loop latency from pulse to done.

Incidents are edge-triggered: each fires once per occurrence and re-arms when the condition clears.

| Event | Condition |
| --- | --- |
| `STARLINK_DROP` | dish `connected` goes true → false. This includes `starlink_rm` disappearing. |
| `SKY_OBSTRUCTION` | `obstruction.currently_obstructed == true` |
| `HIGH_PACKET_LOSS` | `pop_ping_drop_rate >= 0.25` |
| `LATENCY_SPIKE` | `pop_ping_latency_ms >= 150` |
| `ROAD_SHOCK_GFORCE` | Pixel `accel_g`, or its 1 s peak, `>= 1.65` while `speed_mph >= 3` |

Each incident becomes one JSONL line that is appended and `fsync`'d to the black box. The line holds `event`, `detail`, `unix_ms`, `qnx_mono_ns`, `tick`, `tick_clock_cycles`, `tick_interval_us`, `tick_jitter_us`, `device_read_us`, and the full `starlink` and `vehicle` documents exactly as read. The latest 50 incidents stay in memory, and each one is also logged to `slogger2` (`slog2info -b starpulse_outage_monitor`).

### HTTP bridge (`:9202`, CORS `*`, `application/json`)

| Endpoint | Body |
| --- | --- |
| `GET /starlink` | The latest `/dev/starlink` document, plus verbatim top-level copies of `obstruction.currently_obstructed`, `fraction_obstructed`, `valid_s`, `time_obstructed`, `wedge_*`, and `gps.gps_sats` for the Pixel app |
| `GET /vehicle` | The latest `/dev/vehicle` document |
| `GET /events` | A JSON array of real black-box incidents (latest 50) |
| `POST /reports`, `GET /reports` | **Drive Reports.** The Android app POSTs one compact JSON summary (≤ 64 KiB: session id, date, start/stop ET, distance, connected %, drop count, ping p50/p95, downsampled route and worst-section points, findings, next-drive checks, where-to-test-next, plus schema-2 `where` spots, `incidents`, `recs` and `hubs`; new fields need no QNX rebuild because the validator only bounds the fields it knows) when someone taps **Generate Report**; nothing is added during a drive. `outage_monitor` validates and bounds it, replaces a row with the same session id, keeps the newest 50 in memory and appends to a JSON-lines file (`--reports <path>`, default `/tmp/starpulse_drive_reports.jsonl`, which may not survive a reboot on QNX tmpfs, so pass a persistent path to keep reports). `GET /reports` returns the list as a JSON array, oldest first. `201` on add, `400` invalid, `413` too large |
| `GET /metrics` | `tick_count`, `p50_us` / `p95_us` / `p99_us` / `max_us` jitter, `loop_latency{}`, `pulses_missed`, `starlink_connected`, `vehicle_connected`, `event_count`, `blackbox_path`, `sched_policy`, `sched_priority`, `gps_dish_skew{p50_ms,p95_ms,max_ms,samples}` (gap between the phone's GPS fix time and the dish sample read on the same tick; counted only when both are live) and `vehicle_rx_dish_skew{...}` (same gap on the QNX clock, using the QNX receive time) |
| `GET /health` | `{"ok":true,"service":"starpulse_outage_monitor"}` |
| `GET /`, `GET /index.html` | The embedded **Mission Control dashboard** (`text/html`, from `dashboard/index.html`) |
| `GET /capture` | Real drive capture JSONL (`/tmp/starpulse_drive_capture.jsonl`, `application/x-ndjson`), one line per 4 Hz tick, written only while `/dev/starlink` or `/dev/vehicle` is live. `404` until the first live tick (`--capture <path>`, `--no-capture`) |

If a resource manager isn't running, its endpoint returns an explicit `{"connected":false,"status":"starlink_rm_unavailable",...}` (or `vehicle_rm_unavailable`).

## Real-time priority bands

StarPulse puts the telemetry path into explicit QNX priority bands. The threads that stamp and detect run as `SCHED_FIFO` above everything else, and reporting runs in the background.

| Band | Thread (binary) | Policy / priority | Flag | Why |
| --- | --- | --- | --- | --- |
| Highest | UDP ingest (`vehicle_rm`) | `SCHED_FIFO` 20 | `--prio` | Each Pixel GPS/speed datagram is stamped with `ClockCycles()` / `CLOCK_MONOTONIC` the moment `recvfrom()` returns |
| | Dish poller (`starlink_rm`) | `SCHED_FIFO` 19 | `--prio` | 500 ms absolute-deadline `clock_nanosleep`, short socket timeouts; after each fresh sample it sends a data-ready pulse (`MsgSendPulse`) to `outage_monitor` |
| | Detector loop (`outage_monitor` main thread) | `SCHED_FIFO` 18 | `--prio` | 250 ms timer pulse (`timer_create` + `SIGEV_PULSE`), reads both devices, edge-triggered incidents |
| Inherited | `/dev/starlink` and `/dev/vehicle` dispatch threads | created at default 10, run at the caller's priority | — | Channels are created without `_NTO_CHF_FIXED_PRIORITY`, so QNX runs each `read()` at the reader's priority (18 for the monitor) |
| Background | Disk writer (`outage_monitor` io_writer) | `SCHED_FIFO` 12 | `--writer-prio` | Black-box append + `fsync` and drive capture, fed by a bounded 256-line queue so disk I/O can't hold up a 250 ms tick |
| Background | HTTP bridge, `vehicle_rm --mirror`, Drive Report storage | default 10 | — | Dashboard and app traffic never preempt telemetry |

How it's implemented (all in [`src/common/rt_sched.hpp`](src/common/rt_sched.hpp)):

- Threads are created with `pthread_attr_setinheritsched(PTHREAD_EXPLICIT_SCHED)` + `pthread_attr_setschedpolicy` / `setschedparam`. The monitor's own loop thread uses the QNX-native `SchedSet(0, 0, SCHED_FIFO, ...)`, and every thread reports what it actually got with `SchedGet()` (including `sched_curpriority`, the priority it runs at right now).
- Locks shared between bands (`g_json_mutex`, `g_mutex`, the writer queue) are initialised as `PTHREAD_PRIO_INHERIT` mutexes, so a low-priority holder is boosted instead of stalling a real-time waiter.
- Pulses vs messages: one-way, non-blocking notifications are pulses (the 250 ms timer and the dish data-ready signal, code `kPulseDishSampleReady`). Synchronous snapshot fetches are messages (`read()` of `/dev/starlink` and `/dev/vehicle` is a `MsgSend`), and messages are what carry the caller's priority to the server.
- `outage_monitor` registers its channel with `name_attach("starpulse_monitor")`; `starlink_rm` finds it with `name_open()`. If either side is missing, nothing fails: the poller retries every 5 s and the monitor keeps its 250 ms timer.
- If a priority isn't granted (not root), the binary logs it and keeps running at the default priority.
- Priority `0` for any `--prio` / `--writer-prio` flag means "don't ask for real-time".

Every binary prints the policy and priority of each thread at startup. `GET /metrics` on `outage_monitor` adds `threads` (policy and priority of `rt_loop`, `io_writer` and `http`), `write_queue` (depth, peak, dropped), and `data_ready` (pulse count, poller-to-monitor hand-off latency, and how old the dish sample is at each tick). On QNX, `pidin -p starlink_rm`, `pidin -p vehicle_rm` and `pidin -p outage_monitor` show each thread's priority (`f` = FIFO).

### Static benchmark: `rt_path_bench`

[`src/bench/rt_path_bench.cpp`](src/bench/rt_path_bench.cpp) measures the highest-priority path with the car parked. No dish or phone is needed:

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

## Pixel 10 ↔ QNX over Wi-Fi: `scripts/laptop_relay.py`

The VM is on the VirtualBox host-only network (`192.168.56.101`), and the phone is on the Starlink Wi-Fi. Run the relay on the laptop (Python 3, no dependencies), or let `StartStarPulse.bat` start it. The Pixel app finds the relay by itself: it broadcasts `STARPULSE_DISCOVER` to UDP 9203 and the relay answers, so the phone uses the address the reply came from (the laptop's Starlink Wi-Fi IP, never a VirtualBox or Hyper-V adapter). You can still type the laptop's Wi-Fi IPv4 (`python scripts\laptop_relay.py --print-wifi-ip`).

```bat
python scripts\laptop_relay.py --qnx-ip 192.168.56.101
```

It forwards UDP `0.0.0.0:9201` → `192.168.56.101:9201` (to `vehicle_rm`) and TCP `0.0.0.0:9202` → `192.168.56.101:9202` (to `outage_monitor`), and prints traffic stats every 10 s. The firewall rules need to be added once, from an Administrator `cmd`:

```bat
netsh advfirewall firewall add rule name="StarPulse vehicle UDP 9201" dir=in action=allow protocol=UDP localport=9201
netsh advfirewall firewall add rule name="StarPulse bridge HTTP 9202" dir=in action=allow protocol=TCP localport=9202
netsh advfirewall firewall add rule name="StarPulse discovery UDP 9203" dir=in action=allow protocol=UDP localport=9203
```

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

### Drive Report works offline

Every recording is also saved on the phone (`filesDir/sessions/session_<start>.jsonl`, saved about every 30 s, as each incident happens, at stop, and whenever the app leaves the screen; the last 5 drives are kept). If the app is closed or killed before **Stop**, the next launch closes that drive at its last saved reading, so **Generate Report** is ready. While recording, the full-width **Start Live Streaming** button turns white and reads **Stop And Generate Report**; tapping it stops the recording, then builds the report. The **Generate Report** button for an earlier saved drive, the **Saved drives on this phone** picker and **Share report** are in the same top **Target & Settings** card, under that button (there is no separate Drive Report card). Without a reachable bridge the app gives `/health` about 2.5 s, then builds the report from the phone's own log; without internet the map is drawn on a lat/lon grid marked "Map tiles unavailable offline" and places are shown as coordinates. The `POST /reports` dashboard row is sent only if the bridge answers, and never blocks the PDF.

### Mission Control dashboard (`dashboard/index.html`)

A single-file, zero-dependency (no CDN, no external fonts) black / white / Royal-Cerulean page. A compact live strip (speed, ping, down/up, obstruction, drop, link) polls `/starlink`, `/vehicle` and `/metrics` every 500 ms, and shows `—` until real data arrives. The **Drive Reports** tab is a two-pane view: the left list has one highlight row per report (date, times, connected %, drops, **Open**); the right pane renders the selected report like the app's Drive Report (route map with numbered weak-spot pins and H-numbered hub sites, then Where, Why this area, All incidents, Next drive recommendations and Candidate Wi-Fi hub sites), with **Download for engineers** (CSV / GeoJSON). A row exists only after someone taps **Generate Report** in the app (`POST /reports`), so a fresh QNX shows "No drive reports yet. Tap Generate Report in the app after a drive." The map uses OpenStreetMap tiles (© OpenStreetMap contributors) and falls back to black with the route only when offline. The **Live Telemetry** tab keeps the tiles, 60 s sparklines and the capture export.

- **Via the laptop relay (no QNX rebuild needed):** run `python scripts\laptop_relay.py --qnx-ip 192.168.56.101`, then open <http://127.0.0.1:9202/>. The relay serves `GET /` and `GET /index.html` from disk and forwards everything else to QNX unchanged.
- **Native on QNX:** `dashboard/index.html` is embedded in `src/outage_monitor/dashboard_html.hpp`. After editing the HTML, run `python3 scripts/embed_dashboard.py` (and `--check` to verify) before `make`.
- **Drive capture:** `outage_monitor` writes `/tmp/starpulse_drive_capture.jsonl` (served on `/capture`), and the relay writes `captures/drive_YYYYMMDD_HHMMSS.jsonl` (git-ignored; `--no-capture` to disable) from real Pixel UDP frames and live `/starlink` responses. The dashboard's **Download Capture** button fetches `/capture`, or exports the browser's own live ticks if it isn't available.

## Evidence of QNX Use

StarPulse QNX is written against the QNX Neutrino 8.0 microkernel — not a POSIX-only subset that could be rebuilt on Linux.

| Area | Headers | APIs / primitives | Files |
| --- | --- | --- | --- |
| Cycle-accurate timing | `<sys/neutrino.h>`, `<sys/syspage.h>` | `ClockCycles()`, `SYSPAGE_ENTRY(qtime)->cycles_per_sec` | `src/common/qnx_timing.hpp`, `src/bench/jitter_bench.cpp` |
| Resource manager | `<sys/iofunc.h>`, `<sys/dispatch.h>`, `<sys/neutrino.h>` | `dispatch_create()`, `iofunc_func_init()`, `iofunc_attr_init()`, `resmgr_attach()` (`/dev/starlink`), `dispatch_context_alloc()`, `dispatch_block()`, `dispatch_handler()`, `iofunc_read_verify()`, `_IO_READ_GET_NBYTES()`, `MsgReply()` + `_RESMGR_NOREPLY` from a per-OCB snapshot, `io_funcs.read` + `io_funcs.read64` + `io_funcs.close_ocb` / `iofunc_close_ocb_default()` | `src/starlink_rm/main.cpp` |
| Networking (io-sock) | `<sys/socket.h>`, `<netinet/in.h>`, `<netdb.h>`, `<poll.h>` | `getaddrinfo()`, non-blocking `connect()` + `poll()`, `SO_RCVTIMEO`/`SO_SNDTIMEO`, `TCP_NODELAY`, `MSG_NOSIGNAL`; hand-written HTTP/2 framing, HPACK encoder, gRPC + protobuf codec (link `-lsocket`) | `src/starlink_rm/starlink_grpc.cpp`, `src/starlink_rm/proto_wire.hpp` |
| Native IPC | `<sys/neutrino.h>`, `<sys/iomsg.h>` | `ChannelCreate()`, `ConnectAttach(..., _NTO_SIDE_CHANNEL, ...)`, `MsgSend()`, `MsgReceive()`, `MsgReply()`, `ConnectDetach()`, `ChannelDestroy()`, custom types above `_IO_MAX`, pulse codes from `_PULSE_CODE_MINAVAIL` | `src/common/ipc_protocol.hpp`, `src/bench/jitter_bench.cpp` |
| Real-time scheduling | `<pthread.h>`, `<sched.h>`, `<sys/neutrino.h>` | Priority bands 20 / 19 / 18 / 12 / 10: `SchedSet()` / `SchedGet()` (incl. `sched_curpriority`), `SCHED_FIFO`, `pthread_attr_setinheritsched(PTHREAD_EXPLICIT_SCHED)` + `setschedpolicy` / `setschedparam`, `PTHREAD_PRIO_INHERIT` mutexes, `clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, ...)`, `pthread_setname_np()` | `src/common/rt_sched.hpp`, `src/vehicle_rm/main.cpp` (`udp_main`), `src/starlink_rm/main.cpp` (`poller_main`), `src/outage_monitor/main.cpp` (`main`, `writer_main`), `src/bench/rt_path_bench.cpp` |
| Client-driven priority inheritance | `<sys/dispatch.h>`, `<sys/neutrino.h>` | `dispatch_create()` / `ChannelCreate(0)` without `_NTO_CHF_FIXED_PRIORITY`, so resource-manager threads run each `MsgSend` at the client's priority; measured by `rt_path_bench` | `src/starlink_rm/main.cpp`, `src/vehicle_rm/main.cpp`, `src/bench/rt_path_bench.cpp` (`rtt_server`) |
| Named channel + data-ready pulses | `<sys/dispatch.h>`, `<sys/neutrino.h>`, `<sys/iomsg.h>` | `name_attach("starpulse_monitor")`, `name_open()` / `name_close()`, `MsgSendPulse()` (`kPulseDishSampleReady`), `MsgReceive()` with `_IO_CONNECT` reply and `_PULSE_CODE_DISCONNECT` → `ConnectDetach(scoid)`, `TimerTimeout(_NTO_TIMEOUT_RECEIVE)` | `src/starlink_rm/main.cpp` (`notify_monitor`), `src/outage_monitor/main.cpp` (`main` loop), `src/common/ipc_protocol.hpp`, `src/bench/rt_path_bench.cpp` |
| Timer pulses | `<sys/neutrino.h>`, `<signal.h>`, `<time.h>` | `ChannelCreate(0)`, `ConnectAttach(_NTO_SIDE_CHANNEL)`, `SIGEV_PULSE_INIT`, `timer_create(CLOCK_MONOTONIC)`, `timer_settime()` (incl. `TIMER_ABSTIME`), `MsgReceive()` in the `outage_monitor` loop (`src/outage_monitor/main.cpp` L1632), `MsgReceivePulse()` in `rt_path_bench`, `ClockCycles()` jitter per tick, `ClockPeriod()` | `src/outage_monitor/main.cpp`, `src/bench/rt_path_bench.cpp` |
| Memory locking | `<sys/mman.h>` | `mlockall()` with `MCL_CURRENT` and `MCL_FUTURE` before the loop starts; non-fatal (a failure is logged through slogger2/stderr and the loop continues), result in the startup line and as `mlockall` in `/metrics`. Note: QNX SDP 8.0 documents `mlockall()` as a no-op that always succeeds (all memory is already locked), so this makes the intent explicit rather than adding new locking | `src/outage_monitor/main.cpp` (`main`, L1552) |
| Bounded device reads | `<sys/neutrino.h>`, `<sys/siginfo.h>` | `TimerTimeout(CLOCK_MONOTONIC, ...)` with `_NTO_TIMEOUT_SEND` + `_NTO_TIMEOUT_REPLY` and a `SIGEV_UNBLOCK_INIT` event, armed immediately before each device `read()` (a `MsgSendv` to the resource manager), 50 ms budget; `ETIMEDOUT` marks that device unavailable for the tick and counts in `device_read_timeouts` in `/metrics` | `src/outage_monitor/main.cpp` (`kDeviceReadTimeoutNs` L155, `arm_device_timeout` L284, `read_device` L306) |
| System logging | `<sys/slog2.h>` | `slog2_register()`, `slog2c()` (link `-lslog2`) | `src/outage_monitor/main.cpp` |
| Second resource manager | `<sys/iofunc.h>`, `<sys/dispatch.h>` | `resmgr_attach("/dev/vehicle")`, the same `MsgReply` + `_RESMGR_NOREPLY` per-OCB snapshot pattern, and a UDP ingest thread | `src/vehicle_rm/main.cpp` |

Toolchain: `q++ -Vgcc_ntox86_64 -std=c++17` (QNX SDP 8.0). See the `Makefile`.

## License

MIT © 2026 Kevin Pinard. See [LICENSE](LICENSE).
