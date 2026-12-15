# Benchmark results

**Measured Dec 14, 2026, parked, QNX SDP 8.0 (GA8.0.6) x86_64 in a VirtualBox VM on a Windows laptop (VirtualBox/Windows schedules the VM).**

These are static benchmark numbers from a parked laptop. They are **not drive data**. The drive logs in this project come from Kevin's own drives, mostly short test drives around Eustis, Florida; there is no fleet or long-haul data.

Raw output: [`2026-12-14_vm_benchmarks.txt`](2026-12-14_vm_benchmarks.txt).

## Headline numbers

All times in microseconds (µs).

| Measurement | Result |
| --- | --- |
| `jitter_bench` IPC round trip (`MsgSend` / `MsgReceive` / `MsgReply`), 10,000 samples, `SCHED_FIFO` 20 | min 1.767 · **p50 1.810** · **p95 3.564** · p99 118.766 · max 647.353 |
| `jitter_bench` IPC round trip, 10,000 samples, `SCHED_FIFO` 20, demo-video run (transcribed from the screen capture) | min 1.809 · **p50 3.542** · **p95 3.774** · p99 123.680 · max 1056.294 |
| `rt_path_bench` `MsgSend`/`MsgReply` round trip, 2,000 samples | min 1.47 · **p50 1.49** · p99 31.88 · max 268.8 |
| `rt_path_bench` pulse hand-off `SCHED_FIFO` 19 → 18, 2,000 samples | min 2.41 · **p50 24.49** · p99 140.4 · max 267.1 |
| `rt_path_bench` 250 ms timer pulse (the `outage_monitor` loop period), 40 samples | min 914.8 · **p50 2299.6** · p99 46600.1 · max 63534.7 · **missed 0** |
| `outage_monitor --ticks 40` tick jitter (39 samples), `SCHED_FIFO` 18 | **p50 1056** · p95 4869 · p99 17128 · max 24260 · **pulses_missed 0** · **device_read_timeouts 0** |
| `outage_monitor --ticks 40` loop latency (40 samples) | **p50 198** · p95 494 · max 1610 |

A second `jitter_bench` run on Dec 14, 2026, in the same QNX SDP 8.0 VirtualBox VM, is the one shown in the demo video: min 1.809 µs, p50 3.542 µs, p95 3.774 µs, p99 123.680 µs, max 1056.294 µs (10,000 samples). That run was made with `starlink_rm`, `vehicle_rm` and `outage_monitor` running. Its numbers are transcribed from the screen capture, not copied from a saved log: [`2026-12-14_vm_jitter_bench_demo_video.txt`](2026-12-14_vm_jitter_bench_demo_video.txt).

An earlier `jitter_bench` run on Dec 2, 2026 measured p50 3.591 µs, p95 4.391 µs (see [CODELAB.md](../CODELAB.md#step-1--verify-deterministic-qnx-ipc-jitter_bench)). The Dec 14 run above is the current headline.

## Priority inheritance, shown in the output

`rt_path_bench` creates its `MsgSend`/`MsgReply` server thread at priority 10. Its `Notes:` line reports:

```
MsgSend/Reply round trip    ran SCHED_FIFO 18; server created at prio 10, ran at 18..18 while serving = client-driven priority inheritance
```

The server was created at priority 10 and ran at priority 18 while serving the priority-18 client, which is QNX client-driven priority inheritance.

## Caveats (please read)

- **VM tails are host scheduling.** QNX runs inside VirtualBox on Windows, and Windows schedules the VM. The median IPC numbers are in the low microseconds, but the p99 and max tails (for example, IPC p99 118.766 µs and the 250 ms timer max of 63534.7 µs) are dominated by host and VM scheduling, not by QNX itself. These are not bare-metal numbers.
- **The 1000 µs timer test and the kernel tick.** The kernel tick (`ClockPeriod`) is 1000 µs. The `timer pulse 1000 us` row reports **2383 missed** periods. Because the timer period equals the tick, this reflects timer granularity when the period equals the tick, not a scheduling failure. Its wake-up latency also sits below about 1000 µs (max 998.5 µs) for the same reason.
- **`/dev` reads were skipped.** The `read /dev/starlink` and `read /dev/vehicle` rows say "skipped: No such file or directory (resource manager not running?)" because `starlink_rm` and `vehicle_rm` were not running during the bench. Likewise, `outage_monitor --ticks 40` ran with no dish and no phone (`starlink_connected:false`, `vehicle_connected:false`, `data_ready` pulses 0).
- **The background-load test was skipped.** `rt_path_bench` can compare `SCHED_OTHER` with `SCHED_FIFO` under CPU load. That run used `--skip-load`, because in the 2-vCPU VM the load phase starved the ssh session. The first attempt, run without `--skip-load`, froze at that point and the VM had to be reset. So there are no load-comparison numbers here.
- The run order: `jitter_bench` ran first. After the reset and a redeploy, `rt_path_bench --samples 2000 --skip-load` ran, then `outage_monitor --ticks 40`.
