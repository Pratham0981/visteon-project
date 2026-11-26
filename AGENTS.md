# Project Agent Memory — Instrument Cluster BLE

## Role & Hardware Split
- **Purpose:** Develop and verify the Bluetooth LE (FR-3, FR-4, FR-5) subsystem independently on a bench ESP32-S3 before merging into the team's Digital Instrument Cluster firmware.
- **Bench board (`/dev/ttyACM0`):** `ESP32-S3` (QFN56 rev `v0.2`, `8 MB` Flash, `8 MB` PSRAM, native USB-Serial/JTAG `303a:1001`, BLE MAC `1c:db:d4:44:58:15`), built via PlatformIO env `bench_esp32s3`.
- **Target board (friend's side):** Waveshare `ESP32-S3-Touch-LCD-5` `Rev 1.1` (`800×480` RGB LCD, touch unused) with `ESP32-S3-WROOM-1` `MCN16R8` (`16 MB` Flash, `8 MB` PSRAM) and external `7Semi ADS1115` 16-bit I2C ADC on `SDA`/`SCL`, targeted via env `target_esp32s3_lcd5`.

## Non-Obvious Constraints
- Keep `pioarduino` release `55.03.313` (Arduino Core `3.3.13`, `ESP-IDF 5.5.6`) — Waveshare's `ESP32_Display_Panel` requires Core `3.0.6+`, while official PlatformIO `espressif32` stays on `2.0.17` and `61.04.00` (Core `4.0.0`) is bleeding-edge.
- Keep `NimBLE-Arduino` `v2.x` (`@^2.5.2`) and decouple Core 0 NimBLE callbacks (`4096`-byte `host_task` stack) from `Serial` I/O, heavy heap allocations, and UI work via FreeRTOS queues (`xQueueOverwrite` / `xQueueSend`) so the target's `800×480` RGB LCD DMA never starves. Call `enableScanResponse(true)` before `setName()` so both the 128-bit service UUID and device name fit legacy ADV + scan response.
- **Phone OS & Nav Protocol (decided Step 2):** **Android only**; single atomic packed little-endian `Nav Frame` (`14..74` bytes) under service `9f1c0001-6b3e-4d7a-9c21-8e5a7c000001` / char `9f1c0001-6b3e-4d7a-9c21-8e5a7c000002` (avoids Android `BluetoothGatt` single-in-flight write queueing issues).
- **Android Companion (`android/`):** Built against `compileSdk 34` / `targetSdk 34` / `minSdk 26` using local Android SDK at `/home/pratham/Android/Sdk` (`android/local.properties`, gitignored) and deployed to USB-connected Android 16 (`I2404`) via `adb`. Note: if `/dev/ttyACM0` TX stalls (`TIOCOUTQ > 0`) after an orphaned monitor exits, `/usr/bin/usbreset 303a:1001` clears the USB-Serial/JTAG pipe.

## Working Rules
- Execute **one small, verifiable task at a time** — build, flash to `/dev/ttyACM0`, verify serial output, explain clearly what was done and how it works, then wait for user confirmation before the next step.
- Ask instead of assuming when hardware, app protocol, or integration scope is unclear.
- Keep all project files inside `/home/pratham/Documents/VISTEON_PRoject`.
- After every verified milestone: update `docs/WORK_LOG.md`, make a clean `git` commit on `main`, and refresh `codebase-memory-mcp` (`index_repository` + `manage_adr`).

## Context Pointers
- **`docs/WORK_LOG.md`** — Read at session start or before planning the next step for completed milestones, build metrics, and test outcomes (**Step 1 complete** `addab69`; **Step 2 complete & OTA verified** `7be6e85`; **Step 3 complete & OTA verified** `2c92c4a`/`ddfd769`; **Step 4A complete & OTA verified** `e214f8d` + **Step 4A Hardening** `28e8528`; **Step 4B complete & OTA verified** on `I2404` Android 16 + `OsmAnd~ 5.4.10`; **Next:** `target_esp32s3_lcd5` `7Semi ADS1115` / `800×480` RGB LCD display integration).
- **`docs/nav_ble_research.md`** — Read before Step 3 / Step 4 for Android BLE rules, planned `Cluster Telemetry` schema, OsmAnd AIDL + demo simulator strategy, and NimBLE `v2.5.2` constraints.
- **`docs/requirements.md`** — Read when scoping GATT characteristics, FR-1..FR-6, or target hardware constraints (`Android only` locked).
- **`codebase-memory-mcp` (`home-pratham-Documents-VISTEON_PRoject`)** — Run `manage_adr(mode="get")` and `index_status` for the persisted ADR and code graph.
