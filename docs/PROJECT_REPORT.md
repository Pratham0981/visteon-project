# Digital instrument cluster | Project report

**2 December 2026 · Code reviewed on `main` at `7eaa078`**

The project has demonstrated Android turn-by-turn navigation on the Waveshare 5-inch dashboard. Battery and fuel also appear on the dashboard and phone, but both values come from firmware presets or USB serial commands. The main gap in the six minimum requirements is reading two physical analog inputs.

## Requirements and evidence

| Requirement | Status | Evidence |
|---|---|---|
| FR-1 · Support a 5-inch display | Demonstrated | The target boot log records the 800 × 480 RGB panel running. The work log records a visual check of the dashboard. |
| FR-2 · Read battery and fuel analog inputs | Open | The 7Semi ADS1115 is selected. Firmware boots at 85% battery and 72% fuel. Its input commands all mark the data as simulated. |
| FR-3 · Support Bluetooth LE | Demonstrated | The bench record covers advertising, connection, reads and notifications. The target record includes disconnect and reconnect. |
| FR-4 · Connect a phone app | Demonstrated | The Android 16 phone check records a connection at MTU 256, telemetry refresh and recovery after toggling Bluetooth. |
| FR-5 · Show phone navigation using GATT | Demonstrated | The target run records a roundabout exit counting down from 21 m to 2 m, followed by a right turn at 705 m. |
| FR-6 · Show fuel level | Demonstrated with simulated input | Both screens display fuel percentage and voltage. The firmware raises a low-fuel warning at 15% and below. Physical accuracy depends on FR-2. |

The hardware observations above come from the [target and phone work log](WORK_LOG.md) and [bench verification record](archive/WORK_LOG_STEPS_0_TO_4.md). The [project brief](requirements.md) defines the six requirements.

## How the system works

**Phone → dashboard.** The Android companion takes turns from OsmAnd or an offline six-leg demo. For live routes, it combines OsmAnd callbacks with a once-per-second route query. The foreground service owns the connection. Its Bluetooth queue sends one operation at a time and replaces pending navigation writes with the newest turn. Each update carries the maneuver, distance to turn, street, ETA and remaining distance together. On reconnect, the service can resend the current route with its original sequence number. [Navigation coordinator](../android/app/src/main/java/com/visteon/cluster/companion/nav/NavSourceCoordinator.kt) · [Phone service](../android/app/src/main/java/com/visteon/cluster/companion/ble/ClusterBleService.kt) · [Bluetooth link](../android/app/src/main/java/com/visteon/cluster/companion/ble/BleLink.kt)

**Inside the cluster.** The ESP32-S3 advertises as `Cluster-BLE`. Its NimBLE callback validates each 14–74 byte navigation frame and passes the latest valid turn through a one-slot FreeRTOS queue. The main loop takes that turn and updates the screen. Disconnecting the last phone clears the route to idle. Both board builds use the same BLE code. Only the Waveshare build includes the display drivers and the 768,000-byte RGB565 drawing canvas in PSRAM. [GATT server](../src/ble_nav_service.cpp) · [Main loop](../src/main.cpp) · [LCD renderer](../src/cluster_display.cpp) · [Board builds](../platformio.ini)

The bench board has 8 MB flash and 8 MB PSRAM. The Waveshare Rev 1.1 has 16 MB flash and 8 MB PSRAM. Both builds pin pioarduino 55.03.313 and NimBLE-Arduino 2.5.2. The Android companion is Kotlin, supports API 26 and up, and targets API 34. [Firmware configuration](../platformio.ini) · [Android configuration](../android/app/build.gradle.kts)

**Dashboard → phone.** The same telemetry state feeds the LCD and two readable Bluetooth characteristics. The standard Battery Level characteristic carries one percentage. The custom eight-byte characteristic carries battery and fuel voltages, percentages and flags. For example, the serial command `preset low` sets battery to 18% and fuel to 14%, triggering both warnings and the simulation flag. Changed values are available to read immediately. The scheduler groups notification attempts at most once per second. [Telemetry inputs](../src/main.cpp) · [Encoding and thresholds](../include/telemetry_protocol.h) · [Notification scheduler](../src/telemetry_scheduler.cpp)

## Verification on 2 December

| Check run for this report | Result |
|---|---|
| Host C++ tests | **14/14 passed** across navigation decoding, telemetry encoding and notification scheduling. |
| Android JVM tests | **71/71 passed** across 10 suites, with zero failures, errors or skips. |
| Firmware builds | **Both passed** using PlatformIO for the bench ESP32-S3 and the Waveshare target. |
| Android debug build and lint | **Build passed. Lint reported 0 errors and 56 warnings.** Of those, 48 concern hardcoded or assembled UI text. Gradle reused the existing APK. |
| Packet compatibility across languages | The production Kotlin encoder fed the production C++ decoder three frames on the host. All matched, including a 74-byte UTF-8 street frame and a 20-byte version for the minimum MTU. In reverse, Kotlin decoded the C++ low preset with both voltages, percentages and all three flags intact. |

The last recorded six-part phone check ran at `9342038`. A subsequent fix at `d7709fc` reset the negotiated packet size on disconnect. Its reconnect case passed in the JVM suite. The JVM tests cover link recovery and OsmAnd data mapping. Actual Bluetooth callbacks, OsmAnd binding and the physical display still need a phone-and-panel run on the current build. [Verification history](WORK_LOG.md)

## Remaining work

1. **Close FR-2 on the Waveshare.** The display expander already initializes I²C on SDA 8 and SCL 9. The ADC needs to share that bus. Demonstrate completion by varying each physical input independently, comparing the reported voltages with measured values, and checking the matching gauge, warning and source flag on both screens. [Board configuration](../include/esp_panel_board_custom_conf.h) · [Hardware backlog](BACKLOG.md)
2. **Address two visible firmware limits.** If BLE initialization fails, the main loop returns before processing serial commands or refreshing the dashboard. The LCD font also draws non-ASCII street-name bytes as spaces, even when the BLE decoder preserves the name correctly. The backlog separately flags possible display tearing and USB logging stalls for hardware verification. [Main loop](../src/main.cpp) · [LCD renderer](../src/cluster_display.cpp) · [Firmware findings](BACKLOG.md)
3. **Close the evidence gaps.** Repeat the phone smoke check on the current build and record the two-input demo. The brief also calls for a final submission with hardware design, results and a project photo. The project name, team roster and final choice of extras are still open. [Phone checklist](BACKLOG.md) · [Submission requirements](requirements.md)
