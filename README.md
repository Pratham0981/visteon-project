# Instrument Cluster — BLE Firmware Workspace

Development workspace for the BLE (`FR-3`, `FR-4`), Android navigation/telemetry (`FR-5`, `FR-6`), and Waveshare `ESP32-S3-Touch-LCD-5` `800×480` RGB dashboard (`FR-1`) subsystems of the digital instrument cluster. Real `7Semi ADS1115` I2C ADC telemetry (`FR-2`), creative extras (`§4`), and final `§5` project report deliverables are tracked in [docs/BACKLOG.md](docs/BACKLOG.md).

## Folder Structure

- `docs/` — Project requirements ([requirements.md](docs/requirements.md)), BLE research ([nav_ble_research.md](docs/nav_ble_research.md)), active backlog ([BACKLOG.md](docs/BACKLOG.md)), work log ([WORK_LOG.md](docs/WORK_LOG.md)), and archived step logs (`docs/archive/`)
- `include/` — BLE configuration, protocol headers, custom Waveshare panel config (`esp_panel_board_custom_conf.h`), and LCD display header (`cluster_display.h`)
- `lib_target/` — Vendored Waveshare display libraries (`ESP32_Display_Panel`, `ESP32_IO_Expander`, `esp-lib-utils`) scoped to `target_esp32s3_lcd5`
- `src/` — Firmware source (`main.cpp`, `ble_nav_service.cpp`, `nav_protocol.cpp`, `telemetry_protocol.cpp`, `telemetry_scheduler.cpp`, `cluster_display.cpp`)
- `tests/` — Host C++ unit tests (`run_host_tests.sh`, `test_nav_protocol.cpp`, `test_telemetry_protocol.cpp`, `test_telemetry_scheduler.cpp`)
- `android/` — Android BLE Companion App (Kotlin, `connectedDevice` foreground service, deterministic route simulator, OsmAnd V2 AIDL live navigation, live telemetry UI)
- `platformio.ini` — PlatformIO environments (`bench_esp32s3` for testing, `target_esp32s3_lcd5` for target board)

## Common Commands

```bash
# Run host C++ protocol & scheduler unit tests
./tests/run_host_tests.sh

# Build for the connected ESP32-S3 bench board (or -e target_esp32s3_lcd5)
pio run

# Build and flash to the connected ESP32-S3
pio run -t upload

# Open serial monitor (115200 baud)
pio device monitor

# Lint, unit-test, and build Android companion debug APK
cd android && ./gradlew lintDebug testDebugUnitTest assembleDebug

# Install Android debug APK over USB adb
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```
