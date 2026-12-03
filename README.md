# Digital Instrument Cluster

A digital vehicle dashboard built on an **ESP32-S3** with a **5-inch (`800×480`) display**, connected over **Bluetooth Low Energy (`Cluster-BLE`)** to an **Android companion app**.

- **Phone → Cluster:** Sends turn-by-turn navigation (turn arrow, distance, street name, and ETA).
- **Cluster → Phone:** Sends live battery and fuel levels plus low-level warnings (`<= 20%` battery, `<= 15%` fuel).

---

## Project Status at a Glance

### What Already Works
- **5-inch Dashboard UI (`target_esp32s3_lcd5`):** Displays Bluetooth connection status, current navigation turn/distance/street/ETA, and battery & fuel gauges on the Waveshare `ESP32-S3-Touch-LCD-5` board.
- **Headless Bench Mode (`bench_esp32s3`):** Runs the same Bluetooth stack and USB test console on a regular ESP32-S3 dev board without needing the screen attached.
- **Android Companion App:** Connects automatically to `Cluster-BLE`, displays live battery/fuel gauges, and streams turns from either:
  - **OsmAnd** (live GPS navigation via AIDL), or
  - **Demo Route Mode** (a built-in 6-step fake route for desk testing).
- **USB Serial Test Commands:** Lets you change battery and fuel values from a laptop terminal for testing.

### What Is Left to Build
- **Real Analog Sensors (`FR-2`):** Reading actual battery and fuel voltages from an external **7Semi ADS1115** I2C ADC. Right now those values are simulated via the USB serial console.
- **Extras & Final Report:** Any extra dashboard features and the final submission write-up/photos (tracked in [docs/BACKLOG.md](docs/BACKLOG.md) and [docs/requirements.md](docs/requirements.md)).

---

## How Everything Connects to each other

```mermaid
flowchart LR
    Phone["Android Companion App (OsmAnd or Demo Route)"]
    Cluster["ESP32-S3 Cluster (5-inch 800x480 Screen)"]
    Sim["USB Serial Test CLI (Future: ADS1115 ADC)"]

    Phone -- "Turn-by-turn directions over BLE" --> Cluster
    Cluster -- "Battery & fuel levels over BLE" --> Phone
    Sim -- "Simulated sensor readings" --> Cluster
```

1. **Navigation:** The Android app picks up the next turn from OsmAnd (or the Demo Simulator), packs it into a small binary message (`14–74` bytes), and writes it to the ESP32-S3 over Bluetooth. The ESP32-S3 passes that update safely from its Bluetooth task (Core 0) to its screen loop (Core 1) so the display stays smooth.
2. **Telemetry:** The ESP32-S3 tracks battery/fuel voltage, percentage, and warning flags. It draws them on the 5-inch screen and sends updates back to the phone at up to once per second.

---

## Codebase Structure (Where Everything Lies)

```text
.
├── platformio.ini     # ESP32-S3 board configs (bench board vs. 5-inch LCD board)
├── include/           # ESP32-S3 headers, BLE UUIDs, and display pin settings
├── src/               # ESP32-S3 C++ firmware
├── lib_target/        # Waveshare 5-inch LCD & I2C expander libraries (target board only)
├── tests/             # C++ unit tests that run directly on your PC
├── android/           # Kotlin Android companion app + JVM tests
├── docs/              # Requirements, progress logs, reports, and backlog
├── bridge-sync.sh     # Sync helper for Drive review notes
└── AGENTS.md          # Project notes and hardware constraints
```

### 1. ESP32-S3 Firmware ([src/](src/) and [include/](include/))

- **[src/main.cpp](src/main.cpp)** — Main entry point (`setup()` / `loop()`). Starts Bluetooth and the screen, listens for USB serial test commands, and keeps the display updated.
- **[src/ble_nav_service.cpp](src/ble_nav_service.cpp)** & **[include/ble_nav_service.h](include/ble_nav_service.h)** — Bluetooth LE server (`Cluster-BLE`). Handles phone connections, receives navigation frames, and sends telemetry notifications safely across ESP32 cores.
- **[include/ble_config.h](include/ble_config.h)** — Bluetooth name (`Cluster-BLE`), MTU (`256`), custom service/characteristic UUIDs, and standard Battery Service (`0x180F` / `0x2A19`) settings.
- **[src/nav_protocol.cpp](src/nav_protocol.cpp)** & **[include/nav_protocol.h](include/nav_protocol.h)** — Unpacks incoming navigation messages (status, 17 turn types, distance, ETA, street name).
- **[src/telemetry_protocol.cpp](src/telemetry_protocol.cpp)** & **[include/telemetry_protocol.h](include/telemetry_protocol.h)** — Packs battery/fuel data into `8`-byte Bluetooth messages and computes `LOW_BATT` (`<= 20%`), `LOW_FUEL` (`<= 15%`), and `SIM` flags.
- **[src/telemetry_scheduler.cpp](src/telemetry_scheduler.cpp)** & **[include/telemetry_scheduler.h](include/telemetry_scheduler.h)** — Rate-limits Bluetooth telemetry notifications to at most 1 per second so updates don't flood the link.
- **[src/cluster_display.cpp](src/cluster_display.cpp)** & **[include/cluster_display.h](include/cluster_display.h)** — Draws the entire `800×480` dashboard screen (BLE status, turn icon/text, street, ETA, battery/fuel bars).
- **[include/esp_panel_board_custom_conf.h](include/esp_panel_board_custom_conf.h)** — Hardware pinout and timing config for the Waveshare `ESP32-S3-Touch-LCD-5` screen (`ST7262` RGB LCD + `CH422G` I2C expander on `SDA=8` / `SCL=9`).
- **[lib_target/](lib_target/)** — Vendored Waveshare display drivers (`ESP32_Display_Panel`, `ESP32_IO_Expander`, `esp-lib-utils`). Only included when building `target_esp32s3_lcd5`.

### 2. PC-Side C++ Tests ([tests/](tests/))

- **[tests/run_host_tests.sh](tests/run_host_tests.sh)** — Compiles and runs all 3 C++ test suites on Linux using `g++` (no ESP32 required).
- **[tests/test_nav_protocol.cpp](tests/test_nav_protocol.cpp)** — Verifies navigation packet decoding and invalid-packet handling.
- **[tests/test_telemetry_protocol.cpp](tests/test_telemetry_protocol.cpp)** — Verifies battery/fuel scaling, byte packing, and warning flags.
- **[tests/test_telemetry_scheduler.cpp](tests/test_telemetry_scheduler.cpp)** — Verifies the 1-second notification rate limiter.

### 3. Android Companion App ([android/](android/))

Kotlin app (`minSdk 26`, `targetSdk 34`) configured in [android/app/build.gradle.kts](android/app/build.gradle.kts). All app code lives under `android/app/src/main/java/com/visteon/cluster/companion/`:

- **[MainActivity.kt](android/app/src/main/java/com/visteon/cluster/companion/MainActivity.kt)** — Main UI screen (scan/connect button, `Demo | OsmAnd` switch, next-step button, turn icon preview, battery & fuel cards).
- **`ble/`** — Phone-side Bluetooth handling:
  - [ClusterBleService.kt](android/app/src/main/java/com/visteon/cluster/companion/ble/ClusterBleService.kt) — Foreground service that keeps the BLE link alive when you switch apps (like opening OsmAnd).
  - [BleLink.kt](android/app/src/main/java/com/visteon/cluster/companion/ble/BleLink.kt) & [ClusterBleManager.kt](android/app/src/main/java/com/visteon/cluster/companion/ble/ClusterBleManager.kt) — Connection, auto-reconnect, and timeout logic.
  - [AndroidBleAdapter.kt](android/app/src/main/java/com/visteon/cluster/companion/ble/AndroidBleAdapter.kt) — Wrapper around Android's `BluetoothGatt` / scanner APIs.
  - [BleGattQueue.kt](android/app/src/main/java/com/visteon/cluster/companion/ble/BleGattQueue.kt) — Queues Bluetooth reads/writes one at a time so Android doesn't drop concurrent requests.
  - [BleConstants.kt](android/app/src/main/java/com/visteon/cluster/companion/ble/BleConstants.kt) & [BlePermissions.kt](android/app/src/main/java/com/visteon/cluster/companion/ble/BlePermissions.kt) — Shared UUIDs, timeouts, and Android Bluetooth permission checks.
- **`nav/`** — Navigation sources:
  - [NavSourceCoordinator.kt](android/app/src/main/java/com/visteon/cluster/companion/nav/NavSourceCoordinator.kt) — Coordinates Demo mode vs. OsmAnd live directions.
  - [OsmAndAidlClient.kt](android/app/src/main/java/com/visteon/cluster/companion/nav/OsmAndAidlClient.kt) — Connects to the OsmAnd app via AIDL to read live route updates.
  - [OsmAndTurnMapper.kt](android/app/src/main/java/com/visteon/cluster/companion/nav/OsmAndTurnMapper.kt) — Translates OsmAnd's turn codes into our 17 cluster turn types.
- **`sim/`** — Built-in test route:
  - [DemoRouteSimulator.kt](android/app/src/main/java/com/visteon/cluster/companion/sim/DemoRouteSimulator.kt) — 6-step offline route for testing turns without GPS.
- **`protocol/`** — Binary packet encoders/decoders (must match the ESP32 C++ headers):
  - [NavProtocol.kt](android/app/src/main/java/com/visteon/cluster/companion/protocol/NavProtocol.kt) — Encodes navigation frames sent to the ESP32-S3.
  - [TelemetryProtocol.kt](android/app/src/main/java/com/visteon/cluster/companion/protocol/TelemetryProtocol.kt) — Decodes battery/fuel frames received from the ESP32-S3.
- **`ui/`** — Custom widgets:
  - [ManeuverView.kt](android/app/src/main/java/com/visteon/cluster/companion/ui/ManeuverView.kt) — Draws all 17 turn-by-turn arrow icons on screen.
- **[android/app/src/main/res/](android/app/src/main/res/)** & **[AndroidManifest.xml](android/app/src/main/AndroidManifest.xml)** — XML screen layouts, strings, colors, and app permissions.
- **[android/app/src/test/](android/app/src/test/)** — 10 unit test files (`71` tests) covering Bluetooth state logic, protocols, OsmAnd turn mapping, and the demo route.

### 4. Project Docs ([docs/](docs/))

- **[docs/requirements.md](docs/requirements.md)** — Hardware specs, `FR-1`..`FR-6` requirements, and team decisions.
- **[docs/PROJECT_REPORT.md](docs/PROJECT_REPORT.md)** — Summary of what's working, verification results, and remaining gaps.
- **[docs/BACKLOG.md](docs/BACKLOG.md)** — Next tasks (`ADS1115` ADC integration, open bug fixes, cleanup items, phone test checklist).
- **[docs/WORK_LOG.md](docs/WORK_LOG.md)** — Engineering log of completed milestones (older Steps 0–4 logs are in [docs/archive/](docs/archive/)).
- **[docs/nav_ble_research.md](docs/nav_ble_research.md)** — Technical background on the BLE design, Android quirks, and NimBLE constraints.
- **[docs/reports/](docs/reports/)** — Visual HTML reports from architecture reviews.

---

## How to Build, Flash, and Test

### 1. Run Unit Tests (No Hardware Needed)

```bash
# C++ protocol & scheduler tests
./tests/run_host_tests.sh

# Android companion JVM tests + lint + debug APK build
cd android && ./gradlew lintDebug testDebugUnitTest assembleDebug
```

### 2. Flash the ESP32-S3

> **Note:** [platformio.ini](platformio.ini) pins `pioarduino 55.03.313` and `NimBLE-Arduino@2.5.2` so the Waveshare display library compiles cleanly.

```bash
# For the Waveshare 5-inch RGB LCD board
pio run -e target_esp32s3_lcd5 -t upload

# OR for a plain ESP32-S3 bench board (default environment)
pio run -t upload

# Open the USB serial console (115200 baud)
pio device monitor
```

### 3. Simulate Battery & Fuel Over Serial

With `pio device monitor` open, type any of these commands to test the gauges and alerts:

```text
help                       # List all commands
status                     # Print current BLE, nav, and telemetry state
batt 45                    # Set battery to 45%
fuel 12                    # Set fuel to 12% (triggers LOW_FUEL warning)
set 80 60                  # Set battery 80% and fuel 60%
preset low                 # Apply low-battery (18%) + low-fuel (14%) preset
preset ok                  # Reset to normal levels (85% battery, 72% fuel)
```

### 4. Install the Android App on a Phone

Make sure `android/local.properties` points to your local Android SDK (`sdk.dir=/path/to/Android/Sdk`), then run:

```bash
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

*(Optional: install **OsmAnd** on the phone if you want to test live map navigation instead of the built-in Demo Route.)*

---

## Quick Pointers for Teammates

- **Adding the `ADS1115` voltage sensors (`FR-2`):** Start with [docs/BACKLOG.md](docs/BACKLOG.md), [include/esp_panel_board_custom_conf.h](include/esp_panel_board_custom_conf.h) (note that the screen's `CH422G` expander already uses I2C on `SDA=8`/`SCL=9`), [include/telemetry_protocol.h](include/telemetry_protocol.h), and [src/main.cpp](src/main.cpp).
- **Changing the 5-inch dashboard look:** Edit [src/cluster_display.cpp](src/cluster_display.cpp).
- **Working on the Android app:** Start in [MainActivity.kt](android/app/src/main/java/com/visteon/cluster/companion/MainActivity.kt), [NavSourceCoordinator.kt](android/app/src/main/java/com/visteon/cluster/companion/nav/NavSourceCoordinator.kt), or [BleLink.kt](android/app/src/main/java/com/visteon/cluster/companion/ble/BleLink.kt).
- **Changing BLE packet formats:** Update both the C++ headers (`include/nav_protocol.h`, `include/telemetry_protocol.h`) and Kotlin files (`protocol/NavProtocol.kt`, `protocol/TelemetryProtocol.kt`), then re-run both test suites.
