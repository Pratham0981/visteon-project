# Instrument Cluster — BLE Firmware Workspace

Bench development workspace for the BLE subsystem of the digital instrument cluster (target: Waveshare `ESP32-S3-Touch-LCD-5`).

## Folder Structure

- `docs/` — Project requirements ([requirements.md](docs/requirements.md)) and engineering work log ([WORK_LOG.md](docs/WORK_LOG.md))
- `include/` — BLE configuration and module headers
- `src/` — Firmware source (`main.cpp`)
- `platformio.ini` — PlatformIO environments (`bench_esp32s3` for testing, `target_esp32s3_lcd5` for target board)

## Common Commands

```bash
# Build for the connected ESP32-S3 bench board
pio run

# Build and flash to the connected ESP32-S3
pio run -t upload

# Open serial monitor (115200 baud)
pio device monitor
```
