# Instrument Cluster — BLE Firmware Workspace

Bench development workspace for the BLE subsystem of the digital instrument cluster (target: Waveshare `ESP32-S3-Touch-LCD-5`).

## Folder Structure

- `docs/` — Project requirements ([requirements.md](docs/requirements.md)), BLE research ([nav_ble_research.md](docs/nav_ble_research.md)), and engineering work log ([WORK_LOG.md](docs/WORK_LOG.md))
- `include/` — BLE configuration and protocol headers
- `src/` — Firmware source (`main.cpp`, `ble_nav_service.cpp`, `nav_protocol.cpp`, `telemetry_protocol.cpp`)
- `android/` — Android BLE Companion App (Kotlin, `connectedDevice` foreground service, deterministic route simulator, live telemetry UI)
- `platformio.ini` — PlatformIO environments (`bench_esp32s3` for testing, `target_esp32s3_lcd5` for target board)

## Common Commands

```bash
# Build for the connected ESP32-S3 bench board
pio run

# Build and flash to the connected ESP32-S3
pio run -t upload

# Open serial monitor (115200 baud)
pio device monitor

# Unit-test and build Android companion debug APK
cd android && ./gradlew testDebugUnitTest assembleDebug

# Install Android debug APK over USB adb
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```
