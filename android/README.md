# StarPulse QNX — Pixel 10 companion app (Android)

Kotlin + Jetpack Compose dashboard for StarPulse QNX, a drive-tested Starlink coverage logger. It runs on a **Google Pixel 10** (Android 15/16).

* Reads the phone's **GPS and IMU hardware** and streams compact JSON frames at **10 Hz over UDP** to QNX `vehicle_rm` (`/dev/vehicle`) on port **9201**.
* Polls QNX **`/dev/starlink`** over HTTP at **2 Hz** (`http://<host>:9202/starlink`). The dashboard splits readouts by source: a **From your phone** card (title includes the phone's own name when Android reports it, for example `From your phone (Pixel 10)`) with two large Speed and G-force tiles plus the monochrome **2005 Toyota Camry-style 0–140 MPH speedometer** (GPS + IMU fusion from this phone, never the dish), and a separate **Starlink Mini dish** card with link status, ping, drop, downlink, uplink, obstruction, and uptime, then firmware and path timings (QNX poll µs, phone→bridge RTT) labeled as such. A **Signal drops** card lists each drop detected from this session's real dish + GPS samples: time, which metric went out, up or down (dish disconnected, ping ≥ 150 ms, packet loss ≥ 25%, blocked sky view), duration, obstruction %, and the road name (looked up after the recording stops).
* The speedometer needle is driven by a real **GPS + IMU speed fusion** (no mock numbers); it shows `— MPH` / `ACQUIRING GPS FIX` until a GPS speed arrives.
* Runs the **Hybrid Outage Engine**. It fires on real outage or degradation and calls three structured tools: `log_outage_incident`, `classify_obstruction_wedge`, and `generate_driver_brief`. The brief is routed either to **Gemini Nano on the device** (offline, $0.00) or to a **cloud API** (online, with a key). Every routing decision is counted, and each incident is appended to `filesDir/starpulse_incidents.jsonl`.
* After a recording stops, **Generate Report** (in the top **Target & Settings** card, directly under the full-width **Start Live Streaming** button) saves the **StarPulse QNX Drive Report** (PDF + JSON in `Downloads/StarPulse`, with a share sheet) for that session, start to stop. It prefers QNX `outage_monitor` `/capture`, `/events` and `/metrics` when the bridge is reachable and falls back to the phone's session, route trail and incident log, labeling the source. Template: title with date and session times; a route map auto-fitted to the drive with a Florida inset (Natural Earth outline) and the section needing the most attention in blue; a start-to-stop timeline with plain-language findings; that section and its one-line score; rule-based checks for the next drive; where to test next (re-drive the worst section at another time of day, plus the next stretch of the same corridor); and the last known position. Road names come from OpenStreetMap Nominatim (1 request/s, identifying User-Agent, cache keyed to 4 decimals); map tiles from OpenStreetMap with a 7-day disk cache, falling back to a plain black map offline. Footer: `Informational drive record — not an emergency or rescue service. Map data © OpenStreetMap contributors.` The app also POSTs a compact JSON summary (route and worst section downsampled, ≤ 64 KiB) to `http://<host>:9202/reports` after the PDF is saved; this never blocks the PDF or share sheet, and if the bridge is unreachable a small note appears under the saved status. The dashboard's Drive Reports list shows it. **Layout:** the former separate **Drive Report** card near the bottom of the screen is gone. All of its controls now sit in the top **Target & Settings** card, under the full-width record button: a divider and a small `DRIVE REPORT` label, the **Generate Report** button (hidden while recording, because **Stop And Generate Report** ends the drive), a short status line (saved path, progress, errors, or the bridge-unreachable note), the **Saved drives on this phone** picker (when more than one saved drive exists and not recording), **Share report** (after a report is saved), and the one-line attribution footer. The long "Builds a report for one drive…" intro paragraph and the "Recording, saved on this phone…" paragraph were removed. Rules are the only source of wording, so the report works with no API key. Current Mini firmware often omits the legacy 12-wedge arrays, so the app no longer draws a wedge radar; obstruction % still comes from `fraction_obstructed`.

**All data comes from real hardware. The app contains no synthetic, mock, or seed telemetry.** When `/dev/starlink` isn't live, the UI shows `Awaiting live QNX / Starlink stream` with dashes (`—`). Before the GPS locks, it shows `Acquiring GPS fix…`.

## Toolchain (pinned)

| Item | Version |
| --- | --- |
| Gradle wrapper | 8.9 |
| Android Gradle Plugin | 8.7.3 |
| Kotlin + Compose compiler plugin | 2.1.21 |
| Compose BOM | 2024.12.01 (Material 3) |
| compileSdk / targetSdk / minSdk | 35 / 35 / 29 |
| applicationId | `com.starpulse.qnx` |
| Gemini Nano | `com.google.mlkit:genai-prompt:1.0.0-beta2` (ML Kit GenAI Prompt API on AICore) |
| JDK | 17 or 21 (Android Studio's bundled JBR works) |

> Why Kotlin 2.1 and not 2.0? The ML Kit GenAI artifacts are compiled with Kotlin 2.2 metadata. A Kotlin 2.0 compiler rejects that ("can read versions up to 2.1.0"), and Kotlin 2.1 reads it. `genai-prompt` beta3–beta5 require a Kotlin 2.3/2.4 stdlib, so beta2 is the newest one that fits AGP 8.7 / compileSdk 35. If Android Studio offers an AGP or Kotlin upgrade, **decline it**.

## Project layout

```
android/
├── settings.gradle.kts, build.gradle.kts, gradle.properties
├── gradlew, gradlew.bat, gradle/wrapper/{gradle-wrapper.jar, gradle-wrapper.properties}
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/ (theme, strings, adaptive launcher icon)
        └── java/com/starpulse/qnx/
            ├── MainActivity.kt
            ├── StarPulseViewModel.kt
            ├── data/SettingsStore.kt                 QNX host IP + optional cloud key (SharedPreferences)
            ├── sensors/VehicleTelemetryStreamer.kt   GPS/NETWORK location + accel/gyro/rotation -> UDP :9201
            ├── network/QnxStarlinkClient.kt          HTTP poller for /dev/starlink JSON (:9202)
            ├── ai/HybridOutageEngine.kt              trigger + tool pipeline + hybrid router + JSONL persistence
            ├── ai/GeminiNanoClient.kt                ML Kit GenAI Prompt API (AICore / Gemini Nano)
            ├── ai/CloudApiClient.kt                  OpenAI (sk-...) or Gemini API over HttpURLConnection
            ├── ai/OutageModels.kt                    OutageIncident, ToolCallRecord, UsageMetrics
            ├── report/{DriveAnalysis.kt, DriveRules.kt, DriveReportBuilder.kt, DriveReportRenderer.kt, RoadNamer.kt, MapTiles.kt, …}
            └── ui/{StarPulseScreen.kt, CamrySpeedometer.kt, RouteTrailMap.kt, theme/Theme.kt}
```

## Build and install on the Pixel 10 (Windows)

**Hardware for the live drive demo:** a Starlink Mini (current generation) dish, a car mount for it, a power adapter or cable that fits the dish's DC barrel-jack power port (12–48 V DC, 60 W), an Android phone (Pixel 10 used; the app needs Android 10 / API 29 or newer), and a Windows laptop running the QNX 8.0 VM. Details and the no-dish option are in the [top-level README](../README.md#hardware-for-the-live-drive-demo).

### 0. One-time phone setup
1. On the Pixel 10, go to **Settings → About phone** and tap **Build number** 7 times.
2. Go to **Settings → System → Developer options** and turn on **USB debugging**.
3. Connect the phone with USB-C and accept the **Allow USB debugging?** prompt (tick "Always allow").

### 1a. Android Studio (easiest)
1. **File → Open…** the `android` folder of your clone, e.g. `%USERPROFILE%\starpulse-qnx\android`
2. Let Gradle sync finish. Decline any "AGP Upgrade Assistant" prompt.
3. Pick **Pixel 10** in the device dropdown and press **Run ▶**.

### 1b. Command line (`cmd`)
```bat
set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
set "ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk"
set "PATH=%JAVA_HOME%\bin;%ANDROID_HOME%\platform-tools;%PATH%"
cd /d %USERPROFILE%\starpulse-qnx\android
gradlew.bat assembleDebug
adb devices
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n com.starpulse.qnx/.MainActivity
```
If Gradle reports `SDK location not found`, create `android\local.properties` containing
the SDK path with escaped backslashes, e.g. `sdk.dir=C\:\\Users\\<you>\\AppData\\Local\\Android\\Sdk`. This file is git-ignored.

### Signing: one shared debug key
Debug builds are signed with `android/keystore/starpulse-debug.jks`, a committed, **public, debug-only** key (passwords `android`, alias `androiddebugkey`; see `android/keystore/README.md`). APKs built in Android Studio, on the command line, or on another machine therefore share one signature and install over each other. Switching to it needs **one** uninstall of any older StarPulse build (`adb uninstall com.starpulse.qnx`), which also clears the app's saved settings and on-phone logs. Never use this key for a release build.

### 2. First launch
1. Tap **Start Live Streaming** and allow **Precise** location. The IMU starts right away. GPS shows `Acquiring GPS fix…` until it locks, which is fastest with a view of the sky.
2. Leave **QNX bridge host IP** blank to have the app find the laptop relay on this Wi-Fi (UDP broadcast to port 9203; `scripts/laptop_relay.py` answers). Or enter the LAN IP of the machine running the StarPulse bridge (see below); there is no Save button, the typed IP (and the optional cloud API key) is saved when the field loses focus, when the keyboard's Done/Next is pressed, and when **Start Live Streaming** is tapped. That override is used first, and the app looks again if it stops answering.
3. The **Gemini Nano (AICore)** row shows `AVAILABLE`, `DOWNLOADABLE`/`DOWNLOADING` (the app starts the AICore download, so stay on Wi-Fi), or `UNAVAILABLE`. If it says unavailable, update **AICore** and **Private Compute Services** in the Play Store, then reopen the app. Until Nano is ready, on-device briefs use a deterministic template built from the same real incident fields, and they're labelled `On-device template (Nano not ready)`.
4. Optional: paste an OpenAI (`sk-…`) or Gemini API key. When the phone has validated internet, briefs then go to the cloud with measured latency and token-based cost estimates.

## Network topology and bridge contract

The QNX VM is on a VirtualBox **host-only** network (`192.168.56.101`), so the phone can't reach it directly. The phone talks to the **Windows laptop** on the same Starlink Wi-Fi. A small bridge on the laptop relays traffic to and from the VM:

```
Pixel 10 --UDP 9201--> laptop bridge --> QNX vehicle_rm (/dev/vehicle)
Pixel 10 <-HTTP 9202-- laptop bridge <-- QNX starlink_rm (/dev/starlink)
```

`scripts\windows\StartStarPulse.bat` sets all of this up in one double-click (firewall, VM, tunnel, relay). By hand: the app finds the laptop by itself (UDP broadcast to port 9203), or find the laptop IP with `ipconfig` (Wireless LAN adapter Wi-Fi → IPv4 Address). Then open the Windows firewall from an **Administrator** `cmd`:
```bat
netsh advfirewall firewall add rule name="StarPulse vehicle UDP 9201" dir=in action=allow protocol=UDP localport=9201
netsh advfirewall firewall add rule name="StarPulse bridge HTTP 9202" dir=in action=allow protocol=TCP localport=9202
netsh advfirewall firewall add rule name="StarPulse discovery UDP 9203" dir=in action=allow protocol=UDP localport=9203
```

### UDP → `:9201` (one JSON object per datagram, 10 Hz)
| key | unit / meaning |
| --- | --- |
| `v`, `src`, `seq` | schema version (1), `"pixel"`, monotonically increasing counter |
| `t_ms`, `mono_ns` | phone UTC epoch ms, phone `elapsedRealtimeNanos` |
| `fix`, `prov` | has a location fix, `"gps"` or `"network"` |
| `lat`, `lon`, `alt_m`, `acc_m` | degrees, metres, horizontal accuracy metres |
| `spd_mps`, `spd_mph`, `brg_deg` | ground speed and course over ground |
| `fix_utc_ms`, `fix_age_ms` | GNSS fix time (UTC) and its age |
| `g`, `g_lon`, `g_lat` | linear-acceleration magnitude, longitudinal (+ = accelerating) and lateral (+ = rightward) g |
| `pitch_deg`, `roll_deg`, `yaw_deg`, `yaw_rate_dps` | phone attitude from the rotation vector, gyro z rate |

Any value the hardware hasn't produced yet is JSON `null`.

### HTTP `GET :9202/starlink` → `/dev/starlink` JSON
`connected`, `status`, `timestamp_ns`, `poll_latency_us`, `device_id`, `software_version`, `uptime_s`, `pop_ping_latency_ms`, `pop_ping_drop_rate` (0–1), `downlink_mbps`, `uplink_mbps`, `currently_obstructed`, `fraction_obstructed` (0–1), `valid_s`, `boresight_azimuth_deg`, `boresight_elevation_deg`, `wedge_fraction_obstructed` (12 floats, 0–1), `is_snr_above_noise_floor`.
Today's Day-1 reply, `{"connected":false,"status":"awaiting_live_dish"}`, is handled and renders the awaiting state.

Assumption: when the dish does send `wedge_fraction_obstructed`, wedge `i` covers `[i·30°, i·30°+30°)` clockwise from north. That is what `classify_obstruction_wedge` uses for labels (for example, wedge 1 is `NE (30°-60°)`). Current Mini firmware often omits those arrays; the app does not invent twelve zeros or draw a wedge radar. If the dish's convention turns out to be offset, change `HybridOutageEngine.wedgeLabel`.

## Outage trigger and hybrid routing
* **Trigger** (edge-detected, re-arms after 3 s healthy, 5 s cooldown): any of `connected` going true→false; `currently_obstructed == true`; `pop_ping_drop_rate >= 0.25`; `pop_ping_latency_ms >= 150`.
* **Route:** no validated internet means a dead zone and goes to `ON_DEVICE_NANO`. Online with a key goes to `CLOUD_API`. Online without a key goes to `ON_DEVICE_NANO`, and the reason is logged. If the cloud call fails, the brief falls back on-device and the fallback is counted.
* **Metrics:** `deadZoneTriggers`, `onlineTriggers`, `onDeviceNanoCalls` (and `nanoModelCalls`), `cloudApiCalls`, `avgNanoLatencyMs`, `avgCloudLatencyMs`, and `totalEstimatedCostUsd`. They're saved to `files/starpulse_usage_metrics.json`.
* **Pull the black box** from a debug build:
  ```bat
  adb exec-out run-as com.starpulse.qnx cat files/starpulse_incidents.jsonl > incidents.jsonl
  ```
