# Wearable Heart Rate Monitoring & Syncing

Swonal supports real-time heart rate monitoring (live BPM, color-coded 5-zone model, post-workout summaries, and Kiosk ↔ Server-App sync) using a **generic-first** design built on the standard **Bluetooth SIG Heart Rate Service (`0x180D` / `0x2A37`)** plus an optional HTTP/WebSocket ingest endpoint for phone/watch companion bridges.

## Supported Wearables & Sensors

### Google Pixel Watch (Wear OS — Pixel Watch 2 / 3 / 4 / 5)

Swonal supports Pixel Watch in two complementary ways:

#### Option 1: Swonal Wear OS Companion App + Google Health Connect (`packages/wear-companion`) — Recommended
A native Wear OS companion (`:wear`) with an optional Android phone Google Health Connect bridge (`:mobile`):
- **Google Health Services (`ExerciseClient`):** Runs a native `STRENGTH_TRAINING` Wear OS workout session with hardware-accelerated PPG heart rate (`DataType.HEART_RATE_BPM`), active calories (`DataType.CALORIES_TOTAL`), and a watch-face **Ongoing Activity** indicator. Supports both `BODY_SENSORS` (Wear OS 3–5) and `android.permission.health.READ_HEART_RATE` (Wear OS 6 / Android 16 on Pixel Watch 5).
- **Live Heart Rate & Kiosk Sync:** Streams live BPM to the Kiosk (`POST /api/heart-rate`, `source: "wear_os"`), displays live weight (lb), reps, current exercise, and rest timer from `/ws`, and auto-starts/ends watch workouts alongside Kiosk sessions.
- **Zero-Typing LAN Discovery:** Automatically discovers the Tonal Kiosk on local Wi-Fi via mDNS/NSD (`_swonal._tcp.`), or accepts Kiosk URL / API token pushed securely from the phone companion over the Wearable Data Layer.
- **Native Android Companion & Google Health Connect (`:mobile`):** A full 4-tab native Jetpack Compose Android Companion (`Lift`, `Workouts`, `History`, `Watch`) with circular Load Dial, safety-guarded weight/mode/accessory controls, routine & exercise library, workout history with 5-zone HR bars & PRs, LAN mDNS discovery (`_swonal._tcp.`), always-reachable emergency **`WEIGHT OFF`**, and write-only **Google Health Connect** sync (while keeping the browser `/companion` web UI intact for iPhone/iOS). Writes completed Pixel Watch workouts idempotently (`clientRecordId = swonal-workout-<id>`) as `ExerciseSessionRecord`, batched `HeartRateRecord`, and `TotalCaloriesBurnedRecord`.
- **In-App Auto-Updates, BSDIFF40 Delta Diffs & Matching Wear APK Push:** Just like the Tonal Kiosk, the Android Companion automatically checks GitHub Releases for newer APKs, downloads compact `BSDIFF40` delta patches (`swonal-wear-mobile-delta-from-v*.bsdiff`) with SHA-256 verification and automatic full-APK fallback, and can download the exact matching-version Wear OS APK (`swonal-wear-v<version>.apk`) to either stream directly to a paired Pixel Watch over Wearable `ChannelClient` (`/swonal/apk/install`) or share/save to `Downloads/` for sideloading via Wear Installer 2 / Bugjaeger.
- **Hardware Safety Boundary:** Wrist controls are strictly read-only telemetry + workout tracking + an always-reachable round-safe red **`WEIGHT OFF`** overlay pinned across all screens whenever resistance is engaged. The watch never engages or mutates motor weight.

> **Wearable Data Layer Pairing Note:** `:wear` and `:mobile` intentionally share the same `applicationId` (`com.swonal.wear`) and must be signed with the same keystore (e.g., both built with `assembleDebug` on the same machine, or both signed with your release keystore) so Play Services Wearable Data Layer delivers config pushes and workout assets between your Pixel Watch and Android phone.

| Pixel Watch — Home | Pixel Watch — Active HUD + `WEIGHT OFF` | Pixel Watch — Post-Workout Summary | Android Phone — Health Connect Bridge |
| :---: | :---: | :---: | :---: |
| ![Pixel Watch Home](screenshots/wear_home.png) | ![Pixel Watch Active HUD](screenshots/wear_workout_hud.png) | ![Pixel Watch Summary](screenshots/wear_summary.png) | ![Android Phone Companion](screenshots/mobile_companion.png) |

Build & install locally:
```bash
cd packages/wear-companion
./gradlew :wear:assembleDebug :mobile:assembleDebug
adb -s <WATCH_SERIAL> install -r wear/build/outputs/apk/debug/wear-debug.apk
adb -s <PHONE_SERIAL> install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

#### Option 2: Direct BLE Heart Rate Sharing (`0x180D`)
Pixel Watch also natively broadcasts standard BLE Heart Rate (`0x180D`):
1. On your Pixel Watch, open **Connected Fitness** (quick settings or Fitbit Exercise settings) and turn on **Heart rate sharing**.
2. On the Tonal Kiosk (with weight **OFF**), tap the **♥ Heart Rate** pill → **Scan Wearables**.
3. Tap your Pixel Watch in the list. If prompted on the watch to confirm Bluetooth pairing, accept it — Swonal automatically retries subscribing to `0x2A37` once bonded and remembers your watch for one-tap **Reconnect**.

> **Android 6.0 (Tonal V1) Note:** BLE scanning on API 23 requires Android Location to be turned on and the Location permission granted. Swonal uses `BluetoothDevice.TRANSPORT_LE` when connecting so dual-mode watches like Pixel Watch connect reliably without GATT 133 errors.

### Apple Watch (watchOS)
watchOS does not natively broadcast BLE `0x180D`, so use either:
- **BLE Broadcaster app** (recommended): Run an app such as **HeartCast**, **ECHO**, or **BlueHeart** on Apple Watch + iPhone, then tap **Scan Wearables** on the Kiosk.
- **HTTP Push API** (optional bridge): Push live BPM samples directly to `POST /api/heart-rate` on the Kiosk or Server-App.

### Chest Straps & Fitness Watches
Standard BLE `0x180D` sensors (Polar H10/Verity Sense, Garmin HRM-Pro / Watch Broadcast Mode, Wahoo TICKR, Whoop) work out of the box.

## Training Zones & Workout Summaries

- **Default 5-Zone Model:** Automatically calculated from each lifter's **Max HR** (default `190 BPM`, editable per profile in the Heart Rate dialog):
  - **Zone 1 (Warm-Up):** `< 60%` Max HR (Slate)
  - **Zone 2 (Fat Burn):** `60–69%` Max HR (Blue)
  - **Zone 3 (Aerobic):** `70–79%` Max HR (Green)
  - **Zone 4 (Threshold):** `80–89%` Max HR (Amber)
  - **Zone 5 (Peak):** `>= 90%` Max HR (Red)
- **Stale & Gap Handling:** Readings older than **8 seconds** are cleared automatically, and offline gaps are excluded from monitored duration and zone totals.
- **Persistence & Sync:** Completing a solo workout saves `heartRateSummary` (`averageBpm`, `peakBpm`, `sampleCount`, `monitoredMs`, `zoneMs`, `zones`) to `workout_sessions.heart_rate_summary_json` on the Kiosk and syncs it to `WorkoutSession.heartRateSummaryJson` on `server-app` (backward-compatible with older peers).

| Tonal V1 Kiosk — Live HR Zone HUD | Tonal V1 Kiosk — Heart Rate & Wearables | Tonal V1 Kiosk — Post-Workout HR Summary |
| :---: | :---: | :---: |
| ![Tonal Kiosk Live HR HUD](screenshots/kiosk_hr_hud.png) | ![Tonal Kiosk Heart Rate Dialog](screenshots/kiosk_hr_dialog.png) | ![Tonal Kiosk Post-Workout HR Summary](screenshots/kiosk_hr_summary.png) |

## HTTP / WebSocket Heart Rate API

Both the Kiosk embedded server and `packages/server-app` expose:
- `GET /api/heart-rate` — Returns the current fresh live reading (`heartRate` or `null`) and active `zones`.
- `POST /api/heart-rate` — Ingests a live reading:
  ```json
  { "bpm": 142, "source": "api", "sensorName": "Apple Watch Bridge" }
  ```
  Validates `bpm` in `25..250`, computes the active zone, records into an active solo workout on the Kiosk, and broadcasts `{ "type": "heart_rate", "heartRate": { ... } }` to connected Web Companion clients.
- `DELETE /api/heart-rate` — Clears the current live reading.

## Hardware Safety
- Opening **Heart Rate & Wearables** is blocked while resistance is engaged.
- If weight engages while the dialog is open (observed across both `telemetryFlow` and `localDaemon.localTelemetry`), the dialog auto-dismisses immediately so **`WEIGHT OFF`** is never obstructed.
