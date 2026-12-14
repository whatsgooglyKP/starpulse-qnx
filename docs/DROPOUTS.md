# StarPulse dropouts: what the link did, and what the QNX side did about it

> Road and town names near the test area are replaced with generic labels (local road A, local road B, ...), and coordinates are left out, because this repository is public.
> Every number below was read from a real StarPulse recording or from the source code in this repo. Anything that was not measured is marked **n/m** (not measured). Nothing is estimated or filled in.

StarPulse QNX logs where a roof-mounted Starlink Mini loses quality while a car moves. This note answers one question: **when the link drops, what happens in the stack, and what do the real drives show?**

## 1. Summary

- **29 drops were read from three Dec 5, 2026 sessions** (afternoon 15, evening 5, morning 9 of the 10 the app counted). 22 were "packet loss high" and 7 were short "sky view blocked" flags. **The dish never reported a disconnect:** the app's counter showed `Dish disconnects: 0` on all three, and both Drive Reports show 100.0% connected.
- Packet-loss drops peaked between 25% (the threshold) and 100%. Obstruction at the drops was 0.5% to 1.0%. The longest listed run was 63 s (morning). The evening list has one run of 4 m 16 s that does not agree with the rest of that report (see section 6).
- In the afternoon drive (3:31 to 3:43 PM) 8 of 14 loss events lasted 3 s or less and 2 lasted 30 s or more (32 s and 38 s). Their durations add up to at most 111.5 s of a drive of about 12 minutes.
- **What `/dev/starlink` serves during a drop** (from the code): a link-quality drop is passed through unchanged. If the dish cannot be polled, the next publish replaces the document with `{"connected":false,"status":"awaiting_live_dish",...}`. It does **not** serve the last good reading.
- **QNX-side detection is now measured from the raw capture plus the black box.** For Dec 5 and Dec 7 quality drops (packet loss, sky-view, ping), every merged run had a matching `outage_monitor` incident. The delay from the dish poll time to the black-box incident has median 122 ms (Dec 5 afternoon), 133.5 ms (Dec 5 evening), 221 ms (Dec 5 morning), 133.5 ms (Dec 7 noon) and 144 ms (Dec 7 afternoon). The largest single delay is 327 ms (Dec 7 afternoon). See section 8.
- **The long durations in the phone Drive Reports are not in the QNX capture.** The evening phone report lists a 4 m 16 s packet-loss drop at 8:45:56 PM. The capture shows that loss run lasted 4.982 s (peak 60%). The afternoon phone report's 31.7 s and 38.2 s loss runs are about 1.4 s and 2.0 s in the capture. The raw capture settles the inconsistency in section 6.2.
- **Same road, repeated drops:** local road A had loss events in the morning and again in the afternoon on Dec 5. That is repeat evidence by road name only; it is not proof of the same spot (section 7).

## 2. What counts as a drop

Two definitions are used and they are kept separate.

| Where | Rule | Source |
| --- | --- | --- |
| Android Drive Report and the "Signal drops" list | LINK: dish not connected. PING: `pop_ping_latency_ms` of 150 or more. LOSS: `pop_ping_drop_rate` of 0.25 or more. OBSTRUCTION: currently obstructed, or obstructed fraction of 0.05 or more. Runs of the same metric less than 2 s apart merge. Duration is the time from the first bad sample to the first later good sample. | `DriveAnalysis.kt`: `PING_THRESHOLD_MS`, `LOSS_THRESHOLD`, `OBSTRUCTION_THRESHOLD`, `MERGE_GAP_MS`, `runsFor()` |
| QNX `outage_monitor` incidents | Edge-triggered, one incident per occurrence: `STARLINK_DROP` (connected true to false), `SKY_OBSTRUCTION` (`currently_obstructed`), `HIGH_PACKET_LOSS` (`pop_ping_drop_rate` of 0.25 or more), `LATENCY_SPIKE` (150 ms or more), `ROAD_SHOCK_GFORCE` (not a link drop). | `src/outage_monitor/main.cpp`: `detect()`, `Config` |

"Packet loss" here is the dish's own ping drop rate to the Starlink network (`pop_ping_drop_rate`), not end-to-end loss on a user connection.

## 3. How the QNX stack handles a drop

| Stage | What the code does | Where |
| --- | --- | --- |
| Poll the dish | `starlink_rm` poller thread (`SCHED_FIFO` 19 by default, `--prio`) calls the dish's local gRPC `get_status` every 500 ms (`--interval-ms`) against absolute `CLOCK_MONOTONIC` deadlines. A slow or failed poll that overruns the period does not burst to catch up. | `src/starlink_rm/main.cpp`: `poller_main()`, `Config` |
| Bound a bad poll | Connect timeout `kPollTimeoutMs` = 2000 ms. The whole call has a deadline of 3 times that (6 s). | `main.cpp` line 85; `src/starlink_rm/starlink_grpc.cpp`: `poll_dish_status()` |
| Dish reachable but degraded | The decoded status is published as live JSON with `connected:true`, the real `pop_ping_drop_rate`, latency, throughput and obstruction fields. If the dish reports an outage, `state` carries its cause name (for example `OBSTRUCTED`, `NO_SATS`, `NO_DOWNLINK`; cause 4 is mapped to `SEARCHING`) and an `outage{cause,duration_ns,...}` object is added. Values are not smoothed or filtered. | `starlink_grpc.cpp`: `telemetry_to_json()`, `outage_cause_name()` |
| Dish unreachable or poll fails | `publish_json(disconnected_json())` replaces the document on that cycle: `{"connected":false,"status":"awaiting_live_dish","target":...}`. **No stale numbers and no last-good reading are kept or served.** One log line is written on each change. | `main.cpp`: `poller_main()`; `starlink_grpc.cpp`: `disconnected_json()` |
| Serve a read | `io_read` copies the current document into a per-open snapshot, so a read never sees a half-updated document. The dispatch thread runs at the reader's priority (client-driven priority inheritance; the channel is not `_NTO_CHF_FIXED_PRIORITY`). | `main.cpp`: `io_read()` |
| Pixel feed | `/dev/vehicle` reports `awaiting_pixel_telemetry` before the first frame. After 5 s without a frame it reports `stale_pixel_telemetry` with `connected:false`, and keeps the last frame under `last_frame` for context only. Readers must honour `connected:false`. | `src/vehicle_rm/main.cpp`: `build_json_locked()` (`--stale-ms`, default 5000) |
| Detect | `outage_monitor` runs at `SCHED_FIFO` 18 on a 250 ms `timer_create` + `SIGEV_PULSE`. Each tick it reads `/dev/starlink` and `/dev/vehicle` and calls `detect()`. A read failure counts as "dish not connected" (`starlink_rm_unreadable`). | `src/outage_monitor/main.cpp`: `main()` loop, `read_device()`, `view_dish()`, `detect()` |
| Record | Each incident is one fused JSONL line (dish and vehicle documents verbatim, QNX monotonic time, `ClockCycles()` stamps, `tick_jitter_us`, `device_read_us`). It goes to the `io_writer` thread (`SCHED_FIFO` 12) through a bounded 256-line queue, so disk writes and `fsync` never run on the 250 ms loop. If the queue is full the line is dropped and counted. | `main.cpp`: `record_incident()`, `enqueue_write()`, `blackbox_write()` |
| Capture | One JSONL line per tick while either source is live. During a dish drop the `"starlink"` field is `null`, so a link outage is visible as a run of null ticks. | `main.cpp`: `capture_tick()` |
| Recover | The next successful poll republishes live JSON and sends a data-ready pulse to the monitor. On the next tick `detect()` sees `connected:true` again and re-arms the edge. **No "link restored" incident is written;** recovery is read from the capture (first non-null `starlink` tick) or from the dish's own `outage` object. | `main.cpp`: `poller_main()`, `notify_monitor()`; `detect()` |

Things the code does **not** do: no debounce or hysteresis (a metric flapping across its threshold fires several incidents; the app merges runs under 2 s, the monitor does not), no restore event, no serving of old values.

Priority bands are the defaults in `src/common/rt_sched.hpp` (vehicle ingest 20, dish poller 19, monitor loop 18, writer 12, default 10). `GET /metrics` reports the policy and priority each thread actually has. A run-time check on the VM has not been recorded here.

## 4. Detection and recovery: design bounds (from the code, not measured)

For a link-quality change on the dish, the time until `outage_monitor` can see it is at most:

`dish poll period (500 ms) + poll duration + one monitor tick (250 ms)`

plus however long the dish takes to update its own `pop_ping_drop_rate`, which is not visible to StarPulse. For a hard failure of the poll (tunnel down, dish unreachable) the `disconnected` document is published only after the poll times out: about 2 s to connect, and up to 6 s if the connection opens but the dish never answers. Recovery has the same granularity: the next 500 ms poll plus the next 250 ms tick. The actual dish-to-monitor delay is observable in `/metrics` (`handoff`, `dish_sample_age_at_tick`) and in the capture (`unix_ms` of the tick minus `polled_at_unix_ms` of the dish document).

What has been measured on the platform, none of it tied to a specific drop:

| Measurement | Value | Source and limits |
| --- | --- | --- |
| `jitter_bench` IPC round trip | p50 1.810 µs, p95 3.564 µs, p99 118.766 µs, min 1.767 µs, 10k samples (Dec 14, 2026; earlier Dec 2 run: p50 3.591 µs, p95 4.391 µs) | `docs/results/`; measured Dec 14, 2026, parked, QNX SDP 8.0 (GA8.0.6) x86_64 in a VirtualBox VM on a Windows laptop |
| `rt_path_bench` table | `MsgSend`/`MsgReply` p50 1.49 µs, p99 31.88 µs; pulse hand-off FIFO 19 → 18 p50 24.49 µs; 250 ms timer pulse p50 2299.6 µs, p99 46600.1 µs, max 63534.7 µs, 0 missed (40 samples); server created at prio 10 ran at 18 while serving (priority inheritance) | `docs/results/2026-12-14_vm_benchmarks.txt`; Dec 14, 2026, parked, same VM. `/dev` read rows skipped (resource managers not running); load comparison skipped (`--skip-load`). Tails reflect host/VM scheduling |
| `outage_monitor` tick jitter (header of the Mission Control dashboard) | p50 about 2.3 to 3.3 ms; max between about 49.8 ms and 195.8 ms in the frames I read | Screen recordings of the laptop dashboard, Dec 5. The max is far below the 250 ms period but not zero. Not tied to a drive. |
| "QNX poll of dish" on the phone | single readouts of 21.6, 81.9, 110.8 and 181.3 ms | Individual frames of phone screen recordings. Not a distribution. |

## 5. Data and where it came from

| Drive | What exists | Where I found it | What it can and cannot show |
| --- | --- | --- | --- |
| **First road test, Dec 3, 2026** | Counts and ranges only: 11 incidents (2 dead-zone triggers and 9 online triggers), top speed 53.0 mph | Kevin's X article draft and his own description. The raw incident file and Black Box Report from that drive are **not** on the shared computer. | No per-incident time, place, duration, ping or recovery. The app then used an older incident scheme, not the thresholds in section 2. |
| **Dec 5, afternoon, 3:31 to 3:43 PM EST** | Drive Report (5.8 mi, 15 drops, 100.0% connected, ping p50/p95 31/49 ms, obstruction avg 0.6%, avg 29 mph) and the in-app "Signal drops this session" list, with time, road, duration, loss and obstruction for all 15 | Screen recordings of the phone app and the laptop dashboard, read frame by frame | Per-drop time, road, duration, peak loss, obstruction. No downlink, no before/after values, no QNX flag. |
| **Dec 5, evening, 8:44 to 8:56 PM EST** | Drive Report (5.8 mi, 5 drops, 100.0% connected, ping p50/p95 26/36 ms, obstruction avg 0.5%, avg 33 mph) and the in-app list | Same | Same limits. |
| **Dec 5, morning session, about 11:14 to 11:16 AM EST** | The in-app list with "Signal drops: 10"; 9 of the entries were readable | Phone screen recording | The 10th entry was scrolled out of view in every frame. No distance or Drive Report for this session is shown. The dashboard list also held a 2:11 to 2:12 PM report with 0 drops, which I did not analyze. |
| **QNX drive capture and black box, pulled about 2:56 PM EST Dec 7** | `starpulse_drive_capture.jsonl` (26,471,068 bytes, 15,645 lines) from Dec 5 10:58:59 AM through Dec 7 12:16:01 PM EST, and `starpulse_blackbox.jsonl` (222,146 bytes, 108 incidents) from Dec 3 through Dec 7 12:16:01 PM. Also `starpulse_drive_reports.jsonl` (35,215 bytes): three Drive Report JSONs, all Dec 5 (2:12 PM, 3:31 to 3:43 PM, 8:44 to 8:56 PM). | Kevin's Google Drive | This is the QNX-side capture that was missing when this note was first drafted. It includes the Dec 5 drives and a short Dec 7 noon session. |
| **QNX drive capture and black box, afternoon Dec 7, pulled 4:46 PM EST** | `starpulse_drive_capture.jsonl` (15,174,650 bytes, 9,444 lines), 3:13:44 PM to 3:54:02 PM EST. A second file, `starpulse_drive_capture_20261207_155407.jsonl`, has the same size and the same SHA-256 (`5f373340…5769ce`), so it is a duplicate. Black box: 68 incidents, 3:14:56 PM to 3:54:02 PM. No reports file was in this upload. | Kevin's Google Drive | Dish readings continue to 3:54:02 PM. Pixel telemetry does not. See section 8. |
| **Dec 7 night drive, 5:30 to 5:59 PM EST** | QNX `starpulse_drive_capture.jsonl` (14,368,446 bytes, 7,128 lines) and `starpulse_blackbox.jsonl` (277,204 bytes, 120 events), 5:30:10 to 5:59:52 PM EST. No reports file. Phone-side Drive Report JSON (68,058 bytes, generated 5:59:26 PM). | Kevin's Google Drive (uploaded folder) | QNX-side timeline, drop metrics and detection delay for the night, and why the phone report stops at 5:47:10 PM. |

All three Dec 5 reports said: *"This report used the phone's own session log. Start the laptop relay and QNX outage_monitor before driving so the report uses the 250 ms QNX capture."* So their drop lists come from the phone's log of the dish readings relayed over the bridge, not from the QNX capture or black box. That is why "flagged by `outage_monitor`" and detection latency are n/m.

A sample Drive Report JSON labeled "TEST DATA, not a real drive" was found in the project's build scratch files, outside the repo. It was not used.

All times below are Eastern Standard Time (UTC-5), as the app displays them.

## 6. Results: the Dec 5 drops

### 6.1 Afternoon drive, 3:31 to 3:43 PM (15 drops, `Dish disconnects: 0`)

| # | Time | Type | Road, as shown | Duration | Peak loss | Obstruction |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 15:31:05 | Packet loss | local road B | 2.1 s | 35% | 0.7% |
| 2 | 15:31:32 | Packet loss | local road B | 6.5 s | 60% | 0.7% |
| 3 | 15:31:44 | Packet loss | local road B | 2.0 s | 48% | 0.7% |
| 4 | 15:32:00 | Packet loss | local road A | 2.0 s | 35% | 0.7% |
| 5 | 15:32:29 | Packet loss | local road A | 1.5 s | 25% | 0.6% |
| 6 | 15:32:46 | Packet loss | local road A | 32 s | 25% | 0.6% |
| 7 | 15:33:34 | Packet loss | local road C | 1.4 s | 30% | 0.6% |
| 8 | 15:33:42 | Packet loss | local road C | 10 s | 75% | 0.6% |
| 9 | 15:34:14 | Packet loss | local road D | 3.5 s | 30% | 0.6% |
| 10 | 15:36:03 | Packet loss | local road E | 1.5 s | 30% | 0.6% |
| 11 | 15:36:11 | Packet loss | local road E | 2.0 s | 40% | 0.6% |
| 12 | 15:38:51 | Packet loss | a state highway | 38 s | 55% | 0.5% |
| 13 | 15:42:06 | Packet loss | no road name in the app list | 2.5 s | 75% | 0.5% |
| 14 | 15:42:18 | Sky view blocked | no road name in the app list | 4.5 s | n/a | 0.6% |
| 15 | 15:42:19 | Packet loss | local road A (name from the Drive Report) | 6.5 s | 100% | 0.6% |

Coordinates the app showed are left out of this public note.

The Drive Report's own summary for this drive: worst section local road B to local road F, 2.73 mi, score 14 (`0 s disconnected, 0 s with ping of 150 ms or more (peak 48 ms), 14 s with loss of 25% or more, obstruction avg 0.7%, max 1%`). Its text says that loss without obstruction "points to coverage rather than the mount".

### 6.2 Evening drive, 8:44 to 8:56 PM (5 drops, `Dish disconnects: 0`)

| # | Time | Type | Road, as shown | Duration | Peak loss | Obstruction |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 20:45:46 | Sky view blocked | local road G (name from the Drive Report) | 0.5 s | n/a | 0.5% |
| 2 | 20:45:48 | Packet loss | local road H (name from the Drive Report) | 2.0 s | 50% | 0.5% |
| 3 | 20:45:56 | Packet loss | local road G (name from the Drive Report) | 4 m 16 s (see below) | 55% | 0.5% |
| 4 | 20:55:43 | Packet loss | local road I (name from the Drive Report) | 1.5 s | 40% | 0.5% |
| 5 | 20:56:16 | Packet loss | local road I (name from the Drive Report) | 1.5 s | 25% | 0.5% |

Rows 1 to 3 are within about 100 to 125 m of this drive's start point, so their coordinates are left out here. The Drive Report's worst section is local road J to a state highway, 1.59 mi, score 5 (`0 s disconnected, 0 s with ping of 150 ms or more (peak 37 ms), 4 s with loss of 25% or more, obstruction avg 0.5%, max 1%`).

**Resolved with the QNX capture.** Row 3 says 55% loss for 4 m 16 s, but the same report counts only 4 s with loss of 25% or more in its worst section. The QNX capture is dense here (about 2 dish polls per second). The loss run that starts at 8:45:52 PM lasts **4.982 s**, peak 60%, and the next loss run is at 8:47:40 PM (5.074 s, peak 70%). There is no multi-minute loss run in the capture. The afternoon phone report's 31.667 s run at 3:32:46 PM is **1.368 s** in the capture (15:32:42), and its 38.219 s run at 3:38:51 PM is **1.986 s** (15:38:47). The phone reports were built from the phone's session log. Those long durations are not reproduced by the 250 ms QNX capture. Read the phone-list durations of 30 s or more as overstated, not as measured link-down time.

### 6.3 Morning session, about 11:14 AM (app header: 10 drops; 9 readable)

| # | Time | Type | Road, as shown | Duration | Peak loss | Obstruction |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 11:14:01 | Sky view blocked | local road A | 0.5 s | n/a | 0.5% |
| 2 | 11:14:02 | Packet loss | local road A | 12 s | 85% | 0.7% |
| 3 | 11:14:05 | Sky view blocked | local road A | 2.0 s | n/a | 0.6% |
| 4 | 11:14:10 | Sky view blocked | local road A | 1.0 s | n/a | 0.7% |
| 5 | 11:14:21 | Packet loss | local road A | 1.9 s | 45% | 0.7% |
| 6 | 11:14:25 | Sky view blocked | local road A | 3.0 s | n/a | 0.8% |
| 7 | 11:14:27 | Packet loss | local road A | 63 s | 80% | 0.8% |
| 8 | 11:15:30 | Sky view blocked | local road K | 0.5 s | n/a | 1.0% |
| 9 | 11:15:34 | Packet loss | local road A | 6.1 s | 75% | 1.0% |

The tenth entry sat above row 1 and was never fully visible; its obstruction value was 0.5%.

### 6.4 Summary statistics (Dec 5 transcribed drops)

| Drive | Drops read | Packet loss | Sky view blocked | Loss peak median (range) | Loss duration median (max) | Obstruction at drops |
| --- | --- | --- | --- | --- | --- | --- |
| Afternoon | 15 of 15 | 14 | 1 | 37.5% (25% to 100%) | 2.3 s (38 s) | 0.5% to 0.7% |
| Evening | 5 of 5 | 4 | 1 | 45% (25% to 55%) | 1.75 s (4 m 16 s, see above) | 0.5% |
| Morning | 9 of 10 | 4 | 5 | 77.5% (45% to 85%) | 9.1 s (63 s) | 0.5% to 1.0% |

Dish disconnects: 0 on all three. Ping: afternoon p50/p95 31/49 ms, evening 26/36 ms (morning n/m). Downlink and uplink at the drops: n/m. Speed at the drops: n/m per drop; the evening report says its drops came at 3 to 50 mph by phone GPS.

### 6.5 Figure

The Dec 5 afternoon position plot is left out of this public note because it places the drops relative to each other on a distance scale. Drops 14 and 15 were at the same spot at the rounding the app used. The other nine afternoon drops are known by road name only.

## 7. Repeat spots across drives

| Place | Morning | Afternoon | Evening | What this does and does not show |
| --- | --- | --- | --- | --- |
| local road A | 4 loss events (45% to 85%, 1.9 s to 63 s) plus sky-view flags | 3 loss events at 15:32 (25% to 35%), plus the 100% / 6.5 s event the report names local road A | none in the list | Repeated **by road name**. The road is long: the evening report's second listed spot on local road A and the afternoon's 100% event are roughly 860 m apart, so the same name is not the same spot. |
| local road B | none | 3 loss events from 15:31:05 to 15:31:44 | none | The report says the drive started at local road B, and gives 3:31 PM as the start. These are drops right where the car was pulling away. |
| local road G / local road H | none | none | 3 events, 20:45:46 to 20:45:56 | Within about 100 to 125 m of the evening drive's start point. |
| a state highway | none | 38 s, 55% | none | The evening report's next-drive advice lists the state highway as a spot "hit in the afternoon and evening". I did not find an evening drop there in the list. That text is the app's, not mine. |

**Start-of-drive clustering.** In both the afternoon and the evening drives, the first three drops come within about the first two minutes of the reported start time and on the road the report gives as the start (afternoon rows 1 to 3: 15:31:05 to 15:31:44; evening rows 1 to 3: 20:45:46 to 20:45:56, about 100 to 125 m from the start point). With one drive each, the data cannot separate "poor view at that spot" from "dish still settling after being mounted or powered" (the phone showed dish uptime of 33 minutes during those first evening drops) or from time-of-day network load. The app's advice makes the same point about testing in the morning and evening. This is a lead to test, not a finding.

## 8. What the raw QNX logs add (Dec 5 and Dec 7)

Times are Eastern Standard Time. QNX runs in a VirtualBox VM on the laptop. GPS and speed below are from the Pixel 10, and only while that UDP stream was present in the capture.

### 8.1 Dec 7 afternoon cutout

The afternoon capture starts at 3:13:44.356 PM, `outage_monitor` tick 1. It ends at 3:54:02.205 PM, tick 2473, with the dish still `live` / `CONNECTED`. The next black-box line is tick 2474 at **3:54:02.455 PM**: `STARLINK_DROP`, dish document `{"connected":false,"status":"awaiting_live_dish"}`, vehicle document `awaiting_pixel_telemetry`. That drop tick is not in the capture, because the capture writes a line only when the dish or the Pixel is live.

**Pixel telemetry.** In the capture, a Pixel document is stored only while `/dev/vehicle` is live. The afternoon has these live stretches:

| Pixel live at QNX | Last new packet received by `vehicle_rm` | Phone `seq` | Notes |
| --- | --- | --- | --- |
| 3:15:16 PM to 3:16:45 PM | 3:16:40.657 PM | 2 to 838 | |
| 3:17:58 PM to 3:18:39 PM | 3:18:34.495 PM | 1169 to 1530 | `seq` continued forward |
| 3:23:45 PM to 3:24:54 PM | 3:24:50.019 PM | 2182 to 2829 | `seq` continued forward |
| 3:25:38 PM to 3:26:43 PM | 3:26:38.516 PM | 2931 to 3527 | `seq` continued forward |
| 3:33:53 PM to 3:40:47 PM | **3:40:42.495 PM** | 3686 to **7761** | Last speed 20.5 mph, GPS provider |
| one tick at 3:43:35.534 PM | 3:43:35.532 PM | **34** | Burst: `vehicle_rm` counts 22 more received packets than at the last earlier live tick (6,527 to 6,549), 22 in its last second, and `seq_gaps` rises 1,235 to 1,247. Coarse network fix, accuracy 1000 m, speed null |

The last sustained Pixel packet is **3:40:42.495 PM**. The capture still marks the Pixel live until 3:40:47.353 PM, which is the 5 s stale timeout (`vehicle_rm --stale-ms`, default 5000) counted from that packet. After 3:40:47 PM the dish kept logging live. So the missing stream is the **Pixel feed**, not the dish.

The phone `seq` counter is a field on the streamer object. `stop()` does not reset it. It starts at 0 when the object is created. The jump from 7761 down to 34 is therefore evidence that the phone created a new streamer, which fits Kevin restarting the app. It is not proof by itself of why the earlier stream stopped. Earlier Pixel gaps on this afternoon resume with a higher `seq`, so those gaps are pauses in delivery, not a counter reset.

**QNX logging stall, then a restart.** From 3:42:47.268 PM (tick 6970) to 3:43:35.534 PM (tick 6971) there is one tick after **48.266 s**. Wall clock and QNX monotonic time both advanced 48.266 s, so this is not a clock step. The dish document on the later tick is byte-for-byte the earlier snapshot: same `polled_at` 3:42:47.043 PM, same dish uptime 3327 s, still `live` / `CONNECTED`. `starlink_rm` did not publish a new poll and did not publish `awaiting_live_dish` during that gap. The same later tick contains a fresh Pixel burst (latest `seq` 34). 8.679 s later, at **3:43:44.213 PM**, the capture tick resets to 1: a new `outage_monitor`. Dish uptime there is 3384 s, 57 s after 3327, matching the wall-clock gap, so the dish itself did not reboot. After this restart the Pixel document is absent for the rest of the file, and later black-box incidents say `awaiting_pixel_telemetry` ( `vehicle_rm` has received no frame since it started).

The same stall-then-restart pattern is in the Dec 5 afternoon capture: 3:43:01.335 PM to 3:43:44.953 PM, 43.618 s, tick +1, identical stale dish snapshot, then a new monitor 6.805 s later at 3:43:52.291 PM. A later single tick at 3:46:48.709 PM on Dec 5 is 146.663 s after the previous tick, with dish uptime still 1163 and a dish poll only 0.588 s newer. Those later Dec 5 lines are followed by the evening session, which has a different monotonic-clock base (a later boot).

**Cause, with confidence.**

- The phone-data cutout that Kevin saw is the Pixel stream stopping at **3:40:42 PM** and not coming back as a continuous stream. Confidence: high that QNX stopped receiving continuous Pixel telemetry then, and that the dish path to QNX stayed live until 3:54:02 PM.
- A short Pixel burst arrived at 3:43:35 PM with a reset `seq`. That fits an app restart. It did not resume the stream. Confidence: medium-high that the phone streamer was recreated; the logs do not show the phone screen.
- At 3:43:44 PM the QNX services restarted. After that, `vehicle_rm` never received a Pixel frame (`awaiting_pixel_telemetry`). The UDP source address on the 3:43:35 PM burst is the same laptop-relay address used for every earlier Pixel frame that afternoon (`192.168.56.1:60199`), so the laptop relay's forwarding socket had not obviously changed. That leans toward the phone not sending, or the phone-to-laptop hop, rather than a new relay process. It does not prove the relay was healthy for HTTP.
- The end of the recording at 3:54:02 PM is a dish-side `awaiting_live_dish` published by `starlink_rm` (poll failed), recorded by `outage_monitor` as `STARLINK_DROP`. The reason string says `dish_reported_disconnected`, but the stored document is `awaiting_live_dish`, which `starlink_rm` writes when its poll fails. It is not a dish outage-cause such as `OBSTRUCTED`. The same ending appears at the end of other sessions, including Dec 7 **12:16:01.623 PM**, close to Kevin's 12:15 PM `io-sock` crash. At noon the dish snapshot had already stopped updating at 12:15:51.982 PM, about 9.4 s before that drop, while the monitor kept ticking. The afternoon ending does not have a crash dump in the uploaded files, so it is not attributed to `io-sock`.

### 8.2 Why Generate Report did not reach QNX

The phone builds the report on the phone, saves the PDF, then POSTs a summary to `http://<bridge-host>:9202/reports` (`ReportPoster.post`, connect timeout 3 s, read timeout 4 s). The laptop relay forwards POST `/reports` unchanged to `outage_monitor`. `outage_monitor` validates the JSON and appends it to `/tmp/starpulse_drive_reports.jsonl`.

If there is no bridge host, the app does not POST and notes "no bridge host set". If the POST throws, the note is "bridge unreachable". Either way the phone can still have a saved report. "Reset for New Drive" clears the saved laptop IP and the discovered host.

The afternoon upload has no reports file. The earlier upload (about 2:56 PM) does have the three Dec 5 reports. The reports file on the VM was deleted during cleanup around 3 PM, after it had been copied to the laptop. A later successful POST would create the file again. It was not there at 4:46 PM. So the afternoon Generate Report did not persist on QNX.

What the logs do **not** show: the phone's on-screen note, whether a host was set, and whether Generate Report was tapped before or after 3:54 PM. After 3:54:02 PM these files contain no further capture lines. If the QNX services or the tunnel were down after that, the POST would fail even if the phone had a host. If Generate Report was tapped while `outage_monitor` was still logging (until 3:54 PM), the missing file means the POST did not arrive or was rejected. The code does not skip the POST merely because the Pixel stream is stale. No payload-size bug is evident: the app caps the POST at 60,000 bytes and the bridge accepts 64 KiB, and the stored Dec 5 reports are 1.5 KB to 21 KB.

Confidence: high that no afternoon report was stored on QNX. Low on which of "no host", "relay/HTTP path failed", or "tapped after the QNX side stopped" happened.

### 8.3 Dropout metrics from the QNX capture

Rules match the app: LOSS `pop_ping_drop_rate` >= 0.25, PING >= 150 ms, OBSTRUCTION `currently_obstructed` or fraction >= 0.05, merge if the next run of the same metric starts less than 2 s after the previous end. Duration is first bad dish-poll time to the first later good dish-poll time. LINK here means `connected:false`. The capture stores no `connected:false` dish document, so these counts have **0 link drops inside the capture**. The black box has the terminal `STARLINK_DROP` after the last capture line.

`scripts/analyze_dropouts.py` reports extra LINK rows. Its LINK test also treats a live dish whose `state` is not `CONNECTED` (for example `NO_DOWNLINK`, `OBSTRUCTED`, `SKY_SEARCH`) as a link drop, and it can insert a link drop for a time gap. Those extra LINK rows are not dish disconnects. They are not used in the table below.

| Drive (QNX capture span, EST) | Unique dish polls | Pixel distance | Loss runs | Sky-view runs | Ping runs | Loss duration median / max | Loss peak median (range) | Ping p50 / p95 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Dec 5 morning, 10:58:59 AM to 11:16:38 AM | 2,114 | 5.27 mi | 12 | 7 | 0 | 2.991 s / 16.015 s | 70.8% (25% to 100%) | 25.1 / 39.9 ms |
| Dec 5 afternoon, 3:29:11 PM to 3:46:48 PM | 1,715 | 4.04 mi | 17 | 2 | 0 | 2.000 s / 6.493 s | 40.0% (25% to 100%) | 29.2 / 49.8 ms |
| Dec 5 evening, 8:40:41 PM to 8:57:37 PM | 2,023 | 2.75 mi | 7 | 1 | 0 | 1.959 s / 5.074 s | 50.0% (25% to 70%) | 24.5 / 35.8 ms |
| Dec 7 noon, 12:13:11 PM to 12:16:01 PM | 321 | 0.01 mi | 12 | 0 | 0 | 2.059 s / 6.020 s | 55.0% (30% to 80%) | 23.8 / 37.1 ms |
| Dec 7 afternoon, 3:13:44 PM to 3:54:02 PM | 4,686 | 5.46 mi | 36 | 12 | 1 | 2.752 s / 21.576 s | 65.8% (25% to 100%) | 28.5 / 51.2 ms |
| Dec 7 night, whole capture, 5:30:10 PM to 5:59:50 PM | 3,548 | 4.17 mi | 62 | 33 | 2 | 2.991 s / 46.957 s | 58.5% (25% to 100%) | 28.5 / 51.7 ms |

Pixel distance ignores jumps over 500 m and only uses Pixel frames that reached QNX. The Dec 5 afternoon phone report said 5.8 mi; the capture's Pixel distance is 4.04 mi because the Pixel stream has gaps and the capture span is not identical to the phone session. The Dec 7 afternoon Pixel stream is live for about 677 s of a 2,418 s capture, so 5.46 mi can undercount the drive.

The Dec 7 afternoon ping run is one event at 3:48:46 PM, 14.956 s, peak 805.9 ms, flagged by the black box (`LATENCY_SPIKE`, 805.9 ms).

Black-box incident counts are larger than merged runs because the monitor is edge-triggered and does not merge runs closer than 2 s. Afternoon Dec 7 black box: 51 `HIGH_PACKET_LOSS`, 15 `SKY_OBSTRUCTION`, 1 `LATENCY_SPIKE`, 1 `STARLINK_DROP`.

### 8.4 Detection delay (previously not measured)

Delay = black-box incident `unix_ms` minus the dish `polled_at_unix_ms` of the first bad sample in the merged run. A run counts as flagged if a black-box event of the matching type falls from 1 s before the run start to 2 s after the run end.

| Drive | Quality-drop runs | Flagged by black box | Detection delay min / median / max |
| --- | --- | --- | --- |
| Dec 5 morning | 19 | 19 | 6 / 221 / 250 ms |
| Dec 5 afternoon | 19 | 19 | 50 / 122 / 244 ms |
| Dec 5 evening | 8 | 8 | 41 / 133.5 / 208 ms |
| Dec 7 noon | 12 | 12 | 42 / 133.5 / 203 ms |
| Dec 7 afternoon | 49 | 49 | 14 / 144 / 327 ms |
| Dec 7 night (whole capture) | 97 | 97 | 2 / 124 / 255 ms |

This is the dish-poll-to-incident delay visible in the logs. It is within the design bound in section 4 for a link-quality change (poll period 500 ms + poll duration + one 250 ms tick), except it does not include time inside the dish before `polled_at`. It is not a measurement of user-traffic recovery. Note that this 122–221 ms median detection delay is end-to-end pipeline latency, set by the dish poll interval and the 250 ms monitor tick, not RTOS scheduling jitter.

The analyzer's "recovery to 80% of pre-drop downlink" is often 0 ms, because the next sample is already at that level. It is not used here as a recovery result.

### 8.5 Reconstructed Drive Report for Dec 7 afternoon

No phone Drive Report for this afternoon is in the uploaded files. A reconstruction from the QNX capture was made outside the repo. It is labeled reconstructed. It has no route and no place names.

- Span of unique dish polls: 3:13:44 PM to 3:53:59 PM EST (the capture's last tick is 3:54:02.205 PM).
- 49 quality-drop runs: 36 packet loss, 12 sky-view, 1 ping.
- Ping p50 / p95: 28.5 / 51.2 ms. Mean obstruction fraction: 1.05%.
- Pixel distance: 5.46 mi, with the undercount caveat above.
- Recorded dish polls are all `connected:true`. The terminal black-box `STARLINK_DROP` is separate.

### 8.6 Figure

[`docs/figures/dropouts_dec7_pm_timeline.svg`](figures/dropouts_dec7_pm_timeline.svg) is a timeline, not a map: dish-live recording, Pixel-live stretches, the 48.3 s stall, the short reset-`seq` Pixel burst, the 3:43:44 PM QNX restart, and the 3:54:02 PM `STARLINK_DROP`.


### 8.7 Dec 7 night drive, 5:30 to 5:59 PM (QNX capture, black box and phone report)

**Source.** A Google Drive folder uploaded by Kevin holds the night QNX logs: `starpulse_drive_capture.jsonl` (14,368,446 bytes, 7,128 lines, 5:30:10.782 to 5:59:52.535 PM EST) and `starpulse_blackbox.jsonl` (277,204 bytes, 120 events, 5:30:27.780 to 5:59:52.779 PM). There is **no reports file** in that folder. The phone-side report `StarPulse_DriveReport_20261207_175926.json` is used for comparison.

**QNX-side timeline (EST)**

| Time | What the QNX logs show |
| --- | --- |
| 5:30:10.782 PM | Capture starts, monitor tick 1. Dish `live` / `CONNECTED`, uptime 1314 s. |
| 5:30:49 to 5:32:08 PM | Pixel stream live at QNX (phone `seq` 1 to 791). |
| 5:32:08 to 5:34:28 PM | No Pixel at QNX. Dish still live. |
| 5:34:28 to 5:34:54 PM | Pixel live again, phone `seq` restarts at **0**: a new phone streamer. Matches the phone's 5:34 PM saved drive ("recovered after app closed"). |
| 5:34:54 to 5:36:12 PM | No Pixel at QNX. Dish still live. |
| 5:36:12.306 PM | Pixel live, `seq` restarts at **1**. Matches the 5:36 PM phone session start (5:36:13). |
| 5:36:16 to 5:37:42 PM | Drop cluster: loss 100% for 14.477 s, loss 100% for **46.957 s** (5:36:34), loss 100% for 4.989 s, ping 647 ms for 14.911 s. The Pixel speed is low (about 1 to 7 mph). |
| 5:40:30 to 5:47:30 PM | Pixel speed about 0 (stopped). The Pixel stream and the dish both stay live at QNX the whole time. |
| 5:47:30 PM onward | Moving again; 15 to 33 mph from about 5:50 PM. |
| 5:54:55.152 PM to 5:55:48 PM | Pixel absent at QNX for about 53 s. On resume the phone `seq` continues forward (11192 to 11301) and `seq_gaps` rises 45 to 151, so the same phone streamer kept counting while its packets did not arrive. Dish live. |
| 5:57:46 PM | Black box `LATENCY_SPIKE`, 2101.7 ms. |
| 5:59:08.849 PM | Phone session end (phone report). |
| 5:59:12.651 PM | Last new Pixel packet at QNX. |
| 5:59:52.535 PM | Last capture line, dish still `live` / `CONNECTED`, dish poll 2.4 s old. |
| **5:59:52.779 PM** | Next monitor tick (7129): black box `STARLINK_DROP`, dish document `awaiting_live_dish`, vehicle `stale_pixel_telemetry`. Same ending pattern as the earlier sessions. |

The capture has no logging stall: the largest gap between lines is 404 ms and the tick counter never resets.

**Car power loss: not seen in the QNX logs.** Kevin reports his dad turned the car off mid-drive and the Starlink Mini lost power. In the QNX capture every line has the dish `connected:true` and `live`, from 5:30:10 to 5:59:52 PM. The dish uptime goes from 1314 s to 3088 s, in step with the clock, with no reset. The black box has one `STARLINK_DROP`, at **5:59:52.779 PM**, at the end of the recording, not around 5:47 PM. The Pixel shows the car stopped (speed about 0) from about 5:40:30 to 5:47:30 PM, but during that stop QNX kept receiving both the Pixel stream and fresh dish polls. So a power loss that took the Mini offline is **not supported** by these logs for any time before 5:59:52 PM. If the car was switched off, the Mini, the laptop and the phone link kept working, or the switch-off was after 5:59:52 PM. The logs cannot tell which.

**Why the phone report says "last good link 5:47:10.529 PM".** The phone reads QNX `/capture` with a cap of 8,000,000 (`QnxCaptureClient.MAX_CAPTURE_BYTES`). The night capture is 14,368,446 bytes. The first 8,000,000 bytes of the file contain 4,080 lines, and the last of them is timestamped **5:47:10.529 PM**, exactly the report's `last_good_link_ms`. The phone report's dish statistics also match only that prefix: ping p50/p95 27.9/46.1 ms and obstruction avg 1.71% equal the QNX values for the session up to 5:47:10 (27.9/46.2 and 1.71%); the full session is 27.9/51.7 ms and 1.85%. So the phone's "last good link" is where the download stopped, not a link failure. Confidence: high. The phone did reach QNX to download the capture when it built the report.

**Fix (approved Dec 7, 7:51 PM).** The phone now asks `/capture` for its drive session only (`?from_ms=&to_ms=`, padded by 5 s for clock skew) and for the end of that window if it is over the 8,000,000-byte cap (`Range: bytes=-8000000`). `outage_monitor` keeps whole JSONL lines and marks such answers with `X-StarPulse-Capture-Select: 1` (HTTP 206 when only the end was kept). An older `outage_monitor` ignores the new parameters, and the phone then behaves as before, so the fix needs both the new app and a redeployed `outage_monitor`. Plain `/capture` with no parameters is unchanged (the dashboard download still gets the whole file).

**Phone report versus QNX capture**

- The phone report lists 15 signal drops (8 loss, 6 sky-view, 1 ping), all between 5:36:16 and 5:44:42 PM. Each one matches a QNX run within 0.3 s, with similar duration. The 47.026 s loss at 5:36:34 PM is **46.957 s** in the QNX capture, so this long duration is real, unlike the Dec 5 phone-report durations in section 6.2.
- Inside the phone session (5:36:13 to 5:59:08 PM) the QNX capture has **67** quality-drop runs (42 loss, 23 sky-view, 2 ping). The drops after 5:47:10 PM, including a 23.459 s loss run at 5:50:14 PM and a 2101.7 ms ping spike at 5:57:46 PM, are missing from the phone report, consistent with the 8 MB cap.
- Distance: phone report 3.79 mi. QNX Pixel distance for the session is 3.40 mi (whole capture 4.17 mi). The phone report's source line says "Pixel route trail", so its distance may include the phone's own trail.

**Did a drive report reach QNX?** No reports file is in the night folder. The launcher now keeps `starpulse_drive_reports.jsonl` on the VM and backs it up, but it was not uploaded, and the phone said "bridge unreachable" (the POST threw, no HTTP response). So there is still no evidence a night report reached QNX. The report size is not the cause (posted summary about 22 KB, QNX limit 64 KiB).

**Metrics (app rules, unique dish polls, LINK = `connected:false`; analyzer LINK rows from dish `state` are excluded)**

| Drive (QNX capture span, EST) | Unique dish polls | Pixel distance | Loss runs | Sky-view runs | Ping runs | Loss duration median / max | Loss peak median (range) | Ping p50 / p95 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Dec 7 night, whole capture, 5:30:10 to 5:59:50 PM | 3,548 | 4.17 mi | 62 | 33 | 2 | 2.991 s / 46.957 s | 58.5% (25% to 100%) | 28.5 / 51.7 ms |
| Dec 7 night, phone session, 5:36:13 to 5:59:08 PM | 2,744 | 3.40 mi | 42 | 23 | 2 | 2.981 s / 46.957 s | 57.5% (25% to 100%) | 27.9 / 51.7 ms |

Obstruction avg 1.79% (whole capture), 1.85% (session). Black box: 77 `HIGH_PACKET_LOSS`, 39 `SKY_OBSTRUCTION`, 2 `LATENCY_SPIKE`, 1 `ROAD_SHOCK_GFORCE`, 1 `STARLINK_DROP`.

**Detection delay (dish poll to black-box incident):** whole capture 97/97 quality runs flagged, min 2 / median 124 / max 255 ms. Phone session 67/67 flagged, min 7 / median 117 / max 255 ms.

**Reconstructed report:** rebuilt outside the repo from the QNX capture for 5:36:13 to 5:59:08 PM, labeled reconstructed, no route or place names.

**Figure:** [`docs/figures/dropouts_dec7_night_timeline.svg`](figures/dropouts_dec7_night_timeline.svg) now shows the QNX dish row, Pixel-live stretches, QNX quality drops, phone sessions, the 5:47:10 PM 8 MB cut and the 5:59:52 PM `STARLINK_DROP`. No map.

## 9. Limits

- **QNX runs in a VirtualBox VM on the laptop.** Windows schedules the whole VM, so the priority bands order work inside QNX and are not a hard real-time guarantee for the laptop.
- **GPS and speed come from the Pixel 10**, sent to QNX over Wi-Fi at 10 Hz. Locations are only as good as phone GPS and the road-name lookup. The app names roads after a drive stops; some entries still show coordinates.
- **The numbers here were read from screen recordings** of the app and dashboard, not exported data, and are rounded the way the app rounds them. I checked unclear entries against the full-size frames; one value (the second local road I drop, 1.5 s) was corrected that way.
- **Sample size is small:** three drives on one day, one dish, one car, roughly 30 drops. Medians and ranges are descriptive only. No claim is made about Starlink coverage in general.
- **The Dec 5 phone reports came from the phone's log.** The QNX capture now shows that the long durations in those reports (evening 4 m 16 s, afternoon 32 s and 38 s) are much shorter in the 250 ms capture. Detection delay from dish poll to black-box incident is measured in section 8.4.
- **Dec 5 phone-report durations of 30 s or more are overstated** (section 6.2). The Dec 7 night phone report's 47.0 s loss run is confirmed by the QNX capture (46.957 s), so a long phone-report duration is not automatically wrong.
- **The dish's loss figure is its ping drop rate to the Starlink network**, not application throughput.
- **No dish disconnect is stored inside the drive captures.** The black boxes have 9 `STARLINK_DROP` entries (three on Dec 3, Dec 5 morning, Dec 5 evening, Dec 6, Dec 7 noon, Dec 7 afternoon, Dec 7 night). Every one stores the dish document `awaiting_live_dish`, which `starlink_rm` publishes when its poll fails, not a satellite-outage cause. Several sit on the tick right after the last capture line of a session; the Dec 5 afternoon session has none. The afternoon Dec 7 ending is not tied to a crash dump in the uploaded files. The noon Dec 7 ending at 12:16:01 PM is close to the reported 12:15 PM `io-sock` crash, but the dump itself was deleted.
- **Cause is not determined.** Low obstruction with high loss fits "not a view problem", which is what the app's rule says, but network load, dish state and position are not separated.
- The first road test (Dec 3) has counts only (section 5).

## 10. Proposal (not an existing service)

This is a proposal only. StarPulse is an informational drive record, not an emergency or rescue service, and drive data cannot steer satellites. If Starlink or a partner wanted to use mobile data like this, one possible use is to treat roads with repeated drops, seen across several drives, times of day and vehicles, as candidates for where to test a pre-placed Wi-Fi access point or to check a dish mount. That would need far more drives than are shown here, plus checks for time of day and dish state. No such program is claimed to exist, and nothing here claims that Starlink offers a free emergency service.

## Reproduce

- Script: [`scripts/analyze_dropouts.py`](../scripts/analyze_dropouts.py) (Python 3, standard library only). It reads relay captures, outage_monitor captures, black box JSONL and Drive Report JSON, and writes Markdown, JSON and SVG (black, white, `#1A73E8`). Tests: `python -m unittest scripts/test_analyze_dropouts.py -v`. The tests build their own small inputs in a temp directory to exercise the parser; those inputs are not StarPulse data.
- The Dec 5 rows above are kept in a hand-transcribed input file in `docs/data/` (`dec5_pm_transcribed.json`, `dec5_eve_transcribed.json`, `dec5_am_transcribed.json`). `docs/data/` is covered by the repo's `.gitignore` for real drive locations, so those files stay local unless Kevin decides otherwise.
- Figure maps hide the first and last 500 m of any route (`--trim-ends-m`) and print coordinates to 3 decimals (`--coord-decimals`) so a published figure does not reveal the start and stop address.

## Source index

`src/starlink_rm/main.cpp` (`poller_main`, `io_read`, `kPollTimeoutMs`) · `src/starlink_rm/starlink_grpc.cpp` (`poll_dish_status`, `telemetry_to_json`, `disconnected_json`, `outage_cause_name`) · `src/vehicle_rm/main.cpp` (`build_json_locked`, `ingest`) · `src/outage_monitor/main.cpp` (`main` loop, `read_device`, `view_dish`, `detect`, `record_incident`, `capture_tick`, `blackbox_write`, `metrics_json`) · `src/common/rt_sched.hpp` (priority bands) · `android/app/src/main/java/com/starpulse/qnx/report/DriveAnalysis.kt` (thresholds, `runsFor`, section score) · `scripts/laptop_relay.py` (`DriveCapture`).
