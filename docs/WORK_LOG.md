# Engineering & Test Work Log

Chronological record of hardware setup, firmware milestones, verification results, and integration notes for the Digital Instrument Cluster BLE subsystem.

---

## Step 0 — Board Identification, Requirements & Toolchain Setup (2026-11-25)

### Hardware Baseline
- **Bench BLE Test Board (on `/dev/ttyACM0`):**
  - SoC: `ESP32-S3 (QFN56)` (revision `v0.2`), 40 MHz crystal, native USB-Serial/JTAG (`303a:1001`)
  - Memory: `8 MB` Quad SPI Flash (JEDEC `c8:4017`), `8 MB` Embedded PSRAM (`AP_3v3`)
  - Base MAC: `1c:db:d4:44:58:14`
- **Target Instrument Cluster Board (verified from PCB photos):**
  - Board: Waveshare `ESP32-S3-Touch-LCD-5` `Rev 1.1` (`800×480` RGB LCD; touch unused)
  - Module: `ESP32-S3-WROOM-1` (`MCN16R8`) — `16 MB` Flash, `8 MB` PSRAM
  - External ADC (FR-2): `7Semi ADS1115` 16-bit 4-Channel I2C ADC connected via onboard `SDA`/`SCL` terminals
- **Compatibility Note:** Both bench and target boards use the ESP32-S3 SoC (BLE 5.0 / LE only), so BLE firmware transfers directly.

### Toolchain & Decisions
- **Framework:** PlatformIO (`6.2.0.post1`) + Arduino framework via `pioarduino` release `55.03.313` (`framework-arduinoespressif32 @ 3.3.13`, `ESP-IDF 5.5.6`)
  - *Why `pioarduino 55.03.313` instead of legacy `espressif32`:* Waveshare's `ESP32_Display_Panel` library for the 5-inch RGB LCD requires Arduino ESP32 Core `3.0.6+`, while official PlatformIO `espressif32` remains on `2.0.17`. Release `55.03.313` avoids bleeding-edge Core `4.0.0` (`61.04.00`) while staying compatible with both `ESP32_Display_Panel` and `NimBLE-Arduino v2.x`.
- **BLE Stack:** `h2zero/NimBLE-Arduino @ 2.5.2` (lower internal SRAM/Flash usage than Bluedroid, leaving headroom for the 800×480 RGB display framebuffers/DMA).
- **CLI Tools Installed:** `pio` (`/home/pratham/.local/bin/pio`), `esptool v5.7.0` (`/home/pratham/.local/bin/esptool`), `toolchain-xtensa-esp-elf @ 14.4.0+20261030`.
- **Docs Updated:** [requirements.md](requirements.md) updated to match the photographed board (`MCN16R8`) and `7Semi ADS1115` I2C ADC decision.

---

## Step 1 — Minimal NimBLE Advertise & Connect Test (2026-11-25)

### Goal
Verify the ESP32-S3 bench board boots, initializes `NimBLE`, advertises cleanly over BLE, accepts phone connections, logs MTU/connection events over USB-CDC serial, and automatically restarts advertising on disconnect.

### Files Created
- `platformio.ini` — `bench_esp32s3` (`esp32-s3-devkitc1-n8r8`, default) and `target_esp32s3_lcd5` (`esp32-s3-devkitc1-n16r8`) environments with USB-CDC serial flags
- `include/ble_config.h` — Device name (`Cluster-BLE`), preferred MTU (`256`), heartbeat interval (`5000 ms`)
- `src/main.cpp` — Minimal `NimBLE` server with `ClusterServerCallbacks` (`onConnect`, `onDisconnect`, `onMTUChange`), auto-re-advertising on disconnect, and non-blocking 5s `[STATUS]` heartbeat
- `README.md`, `.gitignore`, `docs/requirements.md`

### Build & Test Results
- **Build (`bench_esp32s3`):** `SUCCESS`
  - Image size: `566,405 bytes`
  - RAM: `10.2%` (`33,368 / 327,680 bytes`)
  - Flash: `16.7%` (`558,653 / 3,342,336 bytes`)
- **Flash (`pio run -t upload --upload-port /dev/ttyACM0`):** `SUCCESS`
- **Serial Verification (`115200` baud on `/dev/ttyACM0`):**
  - Observed `NimBLE Started!`, `NimBle host synced.`, `[BLE] Advertising started as 'Cluster-BLE'`, `Address: 1c:db:d4:44:58:15 | Preferred MTU: 256`, and `[STATUS] uptime=5s | peers=0 | advertising=yes`.
- **Over-the-Air Phone Verification:**
  - User connected and disconnected from phone while monitoring via `pio device monitor`; connect and disconnect events verified in terminal logs.
