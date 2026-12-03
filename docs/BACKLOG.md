# Active Backlog & Open Items

Single source of truth for remaining firmware, Android, and documentation work. Items stay here until completed and logged in [WORK_LOG.md](WORK_LOG.md).

---

## 1. Next Hardware Milestone (Target Board)

- **`7Semi ADS1115` I2C ADC Hardware Bring-Up (`FR-2` on `target_esp32s3_lcd5`):**
  - Software driver + shared legacy `I2C0` (`SDA=8`, `SCL=9`) + `CH422G` (`SKIP_INIT_HOST=1`) + non-blocking mV deadband implemented in Stage 2 (`i2c_bus`, `ads1115`, `main.cpp`). Remaining: physically wire `ADS1115` (`0x48`) with voltage dividers and verify live `ADC` (`simulated = false`) readings on target hardware.
- **Remaining Cluster Features & §5 Deliverables ([requirements.md](requirements.md)):**
  - Team creative extras (§4), project name & team member metadata, and final §5 consolidated report + project photo after full target integration.

---

## 2. Open Firmware Audit Findings

- **Stage 2 resolved (`B1`, `A1`–`A9`, `B3`, `B4`, `B6`):** Fixed HWCDC `setTxTimeoutMs(0)` + `!g_bleReady` loop lockout, `cleanupInitFailure()` NimBLE deinit, `kMaxSubscribedPeers = 1` enforcement, advertising restart retry, Core 0/1 notify generation guard, independent 1 Hz telemetry/battery timers + initial sync + inverted curve math, UTF-8 text decoding, double-FB VSYNC swap, and `init()` cleanup/dimension binding.
- **Stage 4 resolved (`A10`, `A11`, `B7`, `B8`, `POLISH-01`):** Switched host test binary build dir out of `/tmp`, added `is_trivially_copyable` `static_assert`s on queue structs, replaced implicit `(IDLE && seq == 0)` disconnect inference with `NavUpdate.from_disconnect`, deferred backlight enable until first rendered frame, added 2-line street wrap + ellipsis, and shortened `navStats`.

---

## 3. Open Android Architecture & Polish Items (Awaiting Go-Ahead)

Visual before-and-after diagrams live in [architecture-review-android-2026-12-02.html](reports/architecture-review-android-2026-12-02.html) (Improvement 1 is **complete** in `4f0eea1..d7709fc`).

| # | Item | Rating | Main Files | Notes |
|---|---|---|---|---|
| 2 | **Collapse the navigation relay:** `NavStatePublisher` has 10 pass-through methods for `NavSourceCoordinator`; merge them and move the demo ticker inside. | Strong | `ble/ClusterBleService.kt`, `nav/NavSourceCoordinator.kt` | Touches `ClusterBleService.kt`; `ClusterBleServiceTest.kt` only tests `NavStatePublisher`. |
| 3 | **Give the OsmAnd link one testable seam:** ~550 lines of bind/poll/reconnect code have no test; put a Binder adapter seam + fake OsmAnd in front. | Worth exploring | `nav/OsmAndAidlClient.kt` | `ADirectionInfo` cannot be constructed directly in plain JVM tests, which sets the seam boundary. |
| 4 | **Answer "has the route ended?" in one place:** Arrival logic is split across 4 places. | Worth exploring | `nav/OsmAndAidlClient.kt`, `nav/NavSourceCoordinator.kt`, `nav/OsmAndTurnMapper.kt` | — |
| 5 | **Decide "ready to connect?" once:** Same 3 checks appear 5 times, and banner refreshes from 8 places. | Worth exploring | `MainActivity.kt`, `ble/ClusterBleService.kt`, `ble/ClusterBleManager.kt` | — |

*(Stage 3 resolved `C2`–`C10`, `D1`–`D3`, and `D6`–`D7`, including `POLISH-02` callback unregistration across `forceRebind` and `shutdown()`. Stage 4 resolved `D5` and `D8`–`D10` across `bridge-sync.sh`, `NavProtocol.kt`, `BlePermissions.kt`, `MainActivity.kt`, `activity_main.xml`, `ManeuverView.kt`, and `DemoRouteSimulator.kt`.)*

---

## 4. Android Live Phone Smoke-Check Checklist (`I2404` + Target/Bench Board)

Run only with user confirmation (`adb install -r`):

1. **Scan & Connect:** Reaches `Connected` with `Ready (MTU 256)`.
2. **Telemetry:** Battery and fuel values appear and update on `Refresh` (`RX` increments).
3. **Demo route:** `Next Step` increments `TX` by 1 with matching `seq`.
4. **Disconnect & Reconnect:** Disconnect resets MTU to `23`; reconnect replays exactly 1 navigation frame with its original `seq`.
5. **Bluetooth toggled off:** Transitions to `Disconnected` + Bluetooth-off banner; recovers to `Connected (MTU 256)` after Bluetooth turns back on.
6. **Stability:** No crash in `adb logcat`.
