# Engineering & Test Work Log

Active work log for the Digital Instrument Cluster BLE subsystem. Detailed logs for **Steps 0–4D** (2026-11-25 to 2026-12-01) are archived verbatim in [WORK_LOG_STEPS_0_TO_4.md](archive/WORK_LOG_STEPS_0_TO_4.md); remaining work and open audit items live in [BACKLOG.md](BACKLOG.md).

## Milestone Index

| Milestone | Date | Commits | Summary |
|---|---|---|---|
| **Step 0 — Baseline & Toolchain** | 2026-11-25 | `addab69` | Verified ESP32-S3 bench + target Waveshare hardware, pinned `pioarduino 55.03.313` & `NimBLE 2.5.2` |
| **Step 1 — Minimal NimBLE** | 2026-11-25 | `addab69` | BLE advertise/connect/disconnect loop verified OTA on `/dev/ttyACM0` |
| **Step 2 — Custom `Nav Frame`** | 2026-11-26 | `7be6e85` | `14..74 B` packed LE `Nav Frame` (`9f1c...0002`), Core 0→Core 1 FreeRTOS queues, verified via nRF Connect |
| **Step 3 — Telemetry (`0x180F` + Custom)** | 2026-11-26 | `2c92c4a`, `ddfd769` | `8 B` `Cluster Telemetry` + SIG `0x2A19`, `<= 1 Hz` notifications, serial CLI (`batt`/`fuel`/`preset`) |
| **Step 4A — Android Companion & Hardening** | 2026-11-26 | `e214f8d`, `28e8528` | Kotlin app (`BleGattQueue`, `ClusterBleService`, 6-leg `DemoRouteSimulator`, `ManeuverView`), `14/14` tests |
| **Step 4B — OsmAnd AIDL & Hardening** | 2026-11-26 | `742b82a`, `19a489e` | `OsmAnd~ 5.4.10` V2 AIDL + `NavSourceCoordinator` + `/interrogate` fixes (`32/32` Android tests) |
| **Step 4C — GATT Ownership & Scheduler** | 2026-11-28 | `e59095f`, `b933ed5`, `472640d`, `ee849f3` | `BleGattQueue` session/timeout recovery, C++ `TelemetryScheduler`, `NavStatePublisher` (`43/43` Android, `7/7` C++) |
| **Step 4D — Full Codebase Audit Fixes** | 2026-12-01 | `c4875ac` | Closed all 25 Gemini audit findings across firmware, Android, and bridge (`56/56` Android, `14/14` C++) |
| **Step 5A — Waveshare 5" RGB LCD** | 2026-12-01 | `9c0db0f` | `800×480` RGB565 dashboard (`target_esp32s3_lcd5`), vendored libs in `lib_target/`, live OsmAnd~ OTA verified |
| **Android `BleLink` Seam Refactor** | 2026-12-02 | `4f0eea1`, `b3692e6`, `9342038`, `7bf3dfd`, `d7709fc` | Isolated Android BLE behind `BleLink`/`AndroidBleAdapter.kt` (`71/71` Android tests, `0` lint errors) |
| **Audit Fixes — Stage 1 (Crash & Safety)** | 2026-12-03 | `ee06fe3` | Safe service startup, BT `STATE_TURNING_ON` resume, `fillRect`/`drawText` bounds guard, mirrored `UTURN_RIGHT` (`78/78` Android, `17/17` C++) |
| **Audit Fixes — Stage 2 (Firmware, NimBLE, LCD & Shared `I2C0`)** | 2026-12-03 | `9d75b86` | Shared legacy `I2C0` + `ADS1115` driver, NimBLE lifecycle/peer limit/notify guards, `loop()`/HWCDC unblock, independent 1 Hz timers + inverted curve math, double-FB VSYNC + UTF-8 (`24/24` C++, both `pio` envs OK) |
| **Audit Fixes — Stage 3 (Android BLE & OsmAnd)** | 2026-12-03 | `c2a482e` | BT power-off receiver, `BleGattQueue` iterative drain/read coalescing/sync failure propagation, circuit breaker/CCCD/scan backoffs, MTU guard, OsmAnd route-active/TTL/arrival/binder fixes (`86/86` Android, `0` lint errors) |
| **Audit Fixes — Stage 4 (Tooling, Parity, UI & Polish)** | 2026-12-03 | `D5`, `D8`–`D10`, `A10`–`A11`, `B7`–`B8`, `POLISH-01` | `bridge-sync.sh` exclusions/NUL/diff cap, repo-local host test dir, `static_assert` POD checks, `NavUpdate` disconnect flag (`POLISH-01`), LCD backlight-on-first-frame + 2-line wrap + shorter stats, Kotlin `NavProtocol` parity, pre-connect UI disable + safe `unbindService`, `ManeuverView` `onMeasure` + 2-digit exit scaling, `ARRIVED`-only sim fix (`25/25` C++, `90/90` Android) |

---

## Step 5A — Waveshare `ESP32-S3-Touch-LCD-5` Bring-up & Android Companion Update (2026-12-01)

### Goal & Hardware Integration
- **Board Verified (`/dev/ttyACM0`):** `Waveshare ESP32-S3-Touch-LCD-5 Rev 1.1` (`MCN16R8`, `16 MB` Flash, `8 MB` OPI PSRAM, USB-Serial/JTAG `303A:1001`, BLE MAC `dc:b4:d9:26:23:bd`).
- **Stock LCD Sanity Check:** Flashed `09_lvgl_Porting_800x480_NO_Touch.bin` at `0x0`; confirmed clean `800×480` backlight + LVGL display bring-up.
- **Target Firmware Integration (`target_esp32s3_lcd5`):**
  - Vendored minimal Waveshare libraries (`ESP32_Display_Panel` `1.0.0`, `ESP32_IO_Expander` `1.0.1`, `esp-lib-utils` `0.1.2`) into `lib_target/`, scoped exclusively to `[env:target_esp32s3_lcd5]` in `platformio.ini` (`lib_extra_dirs = lib_target`, `-DCLUSTER_HAS_LCD=1`, `-Iinclude`).
  - Added `include/esp_panel_board_custom_conf.h` (`800×480` `ST7262` RGB565 at `16 MHz`, `800 * 10` bounce buffer, `CH422G` `0x20` on `I2C0` `SDA=8`/`SCL=9` driving `EXIO2` `LCD_BL` + `EXIO3` `LCD_RST`, `ESP_OPEN_TOUCH 0`).
  - Added `include/cluster_display.h` and `src/cluster_display.cpp` (`768 KB` PSRAM RGB565 canvas rendering BLE state, Nav maneuver/distance/street/ETA, Battery/Fuel telemetry, and bottom `R/G/B/W` strip) and wired `cluster_display::init()` / `syncDisplay()` into `src/main.cpp` on Core 1.
  - Updated `bridge-sync.sh` to exclude `lib_target/*` from `SNAPSHOT.txt`.

### Build, Flash, Serial & Phone Update Results
- **Host C++ (`./tests/run_host_tests.sh`):** `14/14` passed.
- **PlatformIO Builds:** `bench_esp32s3` `SUCCESS` (`RAM 10.3%`, `Flash 17.2%`, `583,293 B` image); `target_esp32s3_lcd5` `SUCCESS` (`RAM 10.7%`, `Flash 10.0%`, `668,173 B` image).
- **Target Flash & Boot (`/dev/ttyACM0`):** Uploaded `668,320 B` (`0x00010000`) + bootloader/partitions, hash verified; confirmed `[LCD] Ready: 800x480 RGB565 (PSRAM total=8388608 B, free=6847400 B)`, `[BLE] Advertising started as 'Cluster-BLE'` (`dc:b4:d9:26:23:bd`), and photo-verified live `DIGITAL CLUSTER` UI on the 5-inch LCD.
- **Android Companion Update (`I2404`, `10BF5Z158200345`):** Built `app-debug.apk`, installed via `adb install -r` (`Success`), and launched `com.visteon.cluster.companion/.MainActivity`.
- **Live OsmAnd~ OTA + Video Verification & Display Label Fix:**
  - Verified live OsmAnd~ navigation streaming over BLE onto the 5-inch LCD (`ROUNDABOUT EX 3` `21 m -> 2 m` -> `RIGHT` `705 m -> 360 m`, `ETA 3 -> 2 min`, `REM 1.4 -> 1.0 km`, `RX 54 -> 69` in video; disconnect `reason=0x213` -> `IDLE` -> clean reconnect `MTU=256`, `rx_ok=74 rx_err=0`).
  - Fixed `src/cluster_display.cpp` empty-street fallback so `NAVIGATING` shows `"Unnamed road"`, `REROUTING` shows `"Recalculating..."`, `ARRIVED` shows `"Destination reached"`, and `IDLE` shows `"Waiting for route..."` / `"Connect Android Companion"`. Rebuilt (`bench_esp32s3`: `583,293 B`; `target_esp32s3_lcd5`: `668,253 B`), flashed `target_esp32s3_lcd5` (`668,400 B` verified) to `/dev/ttyACM0`, and verified clean boot.

---

## Android Refactor — One Seam for the Bluetooth Link (2026-12-02)

### Goal & Design
- Completed Improvement 1 from [HANDOFF_ANDROID_IMPROVEMENT_1.md](archive/HANDOFF_ANDROID_IMPROVEMENT_1.md): isolated all Android Bluetooth code behind a single `BleLink` / `BleLinkEvent` seam without changing app behavior or `ClusterBleManager`'s public API (`ClusterBleService.kt` and `MainActivity.kt` unchanged).
- All 5 BLE timers (scan 12 s, connect 10 s, MTU 3.5 s, discovery 8 s, GATT op 4 s) moved behind the seam.

### Changes (`4f0eea1`, `b3692e6`, `9342038`, `7bf3dfd`, `d7709fc`)
- **`4f0eea1`:** Removed unused `BleGattQueue` members (`attachGatt()`, `currentSessionId()`, public `Handler` constructor, `onDescriptorWrite()`, test-only getters); made `clear()` private.
- **`b3692e6`:** Moved Android Bluetooth classes verbatim into `AndroidBleAdapter.kt`.
- **`9342038`:** Added `BleLink.kt` (`BleLink`, `BleLinkEvent`, `BleTransport`, `BleClock`, `BleLinkController` with single `onTransportEvent` stale-link gate), slimmed `ClusterBleManager.kt` (`1087` -> `220` lines), stripped Android types from `BleGattQueue.kt`, and rebuilt `ClusterBleManagerTest` (`9`) + added `BleLinkTest` (`17`).
- **`7bf3dfd`:** Logged milestone & live phone verification on `I2404`.
- **`d7709fc` (review fixes):** Reset `negotiatedMtu = 23` inside `BleLinkController.detachAndCloseLink()`, updated `BleLinkTest` to cover MTU-timeout fallback on reconnect after MTU 256, inlined single-caller `AndroidGattSession` into `AndroidGattLink`, removed test-only `BleGattQueue.isSessionWedged()`, and refreshed `codebase-memory-mcp`.

### Verification
- **Android Gradle (`d7709fc`):** `:app:testDebugUnitTest` `71/71` passed across `10` classes (`BleGattQueueTest` `5`, `BleLinkTest` `17`, `ClusterBleManagerTest` `9`, other `7` files unchanged at `40`); `lintDebug` `0` errors; `assembleDebug` `BUILD SUCCESSFUL`.
- **Live phone check on `I2404` (`9342038`):** All 6 checks passed (MTU 256 connect, telemetry read/refresh, demo route TX/seq, disconnect/reconnect replay, Bluetooth off/on recovery, zero crashes in `logcat`).
- **Not re-run:** Host C++ tests, PlatformIO builds (firmware unchanged), and post-`d7709fc` live phone check.

## End-to-end project review (2026-12-02)

Reviewed `main` at `7eaa078` against FR-1 through FR-6. The [project report](PROJECT_REPORT.md) records the two data paths, prior hardware evidence and the open ADS1115 milestone.

Both firmware build environments passed. The host suite passed 14/14 and Android passed 71/71 across 10 suites. Android debug assembly succeeded and lint reported 0 errors and 56 warnings. A host check passed real Kotlin-encoded 14-, 20- and 74-byte navigation frames into the firmware decoder and returned C++-encoded low-preset telemetry to the Android decoder. Device evidence comes from the earlier target and phone runs above.

## Code review, pass 1 of 6 | Firmware startup and recovery (2026-12-02)

Reviewed source baseline `c09d2ac`. The three startup findings were already listed in [BACKLOG.md](BACKLOG.md). This pass checked the failure branches and reproduced the first finding on the host.

| Trigger | Consequence | Evidence |
|---|---|---|
| BLE initialization returns false | After drawing the startup error once, the main loop stops processing USB commands and refreshing the dashboard until reboot. | Ran production `setup()` and `loop()` with stubbed peripherals and a pending `help` command. Over 40 iterations, the failure case made zero serial polls, issued zero further render calls and never retried BLE. The success control consumed the command and issued 40 render calls. [Main loop](../src/main.cpp) |
| BLE initialization fails after NimBLE starts | The failure handler deletes the application queues and clears pointers while NimBLE retains its host and any server it created. A future retry would inherit that partial setup. | Traced the advertising-start failure through `cleanupInitFailure()` and checked the ownership and deinitialization paths in the installed NimBLE-Arduino 2.5.2 source. [BLE service](../src/ble_nav_service.cpp) |
| LCD board initialization fails after canvas allocation | BLE-only operation retains 768,000 bytes of unused PSRAM and the board object if allocated. | Traced board initialization, missing LCD and board startup failure returns after allocation. [LCD startup](../src/cluster_display.cpp) |

The 14 existing host tests passed. They exercise protocol and scheduler logic. Device-level failure behavior remains unmeasured.

**Review sequence.** 1. Firmware startup and recovery (complete). 2. Firmware BLE callbacks, subscriptions and disconnects. 3. Navigation and telemetry formats, scheduling and parity with Android. 4. LCD rendering and serial input/output. 5. Android BLE connection, queue and service lifecycle. 6. Demo and OsmAnd navigation, UI state and test/build/bridge tooling.

---

## Audit Fixes — Stage 1: Immediate Crash & Safety Fixes (2026-12-03)

### Changes Applied (`C1`, `B2`, `B5`, `D4`)
- **`C1` (`MainActivity.kt`, `ClusterBleService.kt`):** Switched foreground-bound service start in `MainActivity.startBleConnectionFlow()` from `ContextCompat.startForegroundService()` to `startService()`, and updated `ClusterBleService.onStartCommand()` (via `handleScanAndConnectStart()`) to validate BLE permissions, location, and Bluetooth state before calling `promoteToForegroundIfPermitted()` and `startScanAndConnect()`, calling `stopSelfCompat()` safely if promotion fails. Added 3 JVM tests in `ClusterBleServiceTest.kt`.
- **`D4` (`MainActivity.kt`):** Extracted `ConnectBluetoothTransitions` so `RESULT_OK` from `ACTION_REQUEST_ENABLE` while Bluetooth is still `STATE_TURNING_ON` (`!isBluetoothEnabled()`) keeps `PendingConnectStep.READY_AFTER_BLUETOOTH` instead of resetting to `NONE`, and `bluetoothStateReceiver` resumes `startBleConnectionFlow()` when `BluetoothAdapter.STATE_ON` arrives (and clears on `STATE_OFF`). Added 4 JVM tests in `MainActivityBluetoothFlowTest.kt`.
- **`B2` (`src/cluster_display.cpp`):** Added early return `if (x0 >= x1 || y0 >= y1) return;` in `fillRect()` after coordinate clamping to prevent `std::fill()` inverted-span UB; added `x >= kWidth || y >= kHeight` early return and `maxWidthPx = std::min(maxWidthPx, kWidth - x)` clamping in `drawText()`.
- **`B5` (`src/cluster_display.cpp`):** Split `NavManeuver::UTURN_RIGHT` into its own `case` in `drawManeuverIcon()` mirroring all X offsets around `cx`. Added host test suite `tests/test_cluster_display.cpp` (via `CLUSTER_DISPLAY_HOST_TEST=1` hooks in `include/cluster_display.h`) and wired it into `tests/run_host_tests.sh`.

### Verification
- **Host C++ (`./tests/run_host_tests.sh`):** Passed (`telemetry_scheduler` `8/8`, `telemetry_protocol` `3/3`, `nav_protocol` `3/3`, `test_cluster_display` `3/3` checks).
- **PlatformIO Builds:** `target_esp32s3_lcd5` `SUCCESS` (`668,373 B` image, `RAM 10.7%`, `Flash 10.0%`); `bench_esp32s3` `SUCCESS` (`583,293 B` image, `RAM 10.3%`, `Flash 17.2%`).
- **Android Gradle (`lintDebug testDebugUnitTest assembleDebug`):** `BUILD SUCCESSFUL`; `78/78` JVM tests passed across `11` suites (`0` skipped, `0` failed); `lintDebug` `0` errors (`56` existing warnings); `assembleDebug` succeeded.
- **Not run (requires user confirmation):** Hardware flash (`pio run -t upload`) and phone install (`adb install -r`).

---

## Audit Fixes — Stage 2: ESP32-S3 Core Firmware, NimBLE, LCD & Shared `I2C0` (2026-12-03)

### Changes Applied (`B1`, `A1`–`A9`, `B3`, `B4`, `B6`)
- **`B1` (`include/i2c_bus.h`, `src/i2c_bus.cpp`, `include/ads1115.h`, `src/ads1115.cpp`, `include/esp_panel_board_custom_conf.h`, `src/main.cpp`):** Added shared legacy `driver/i2c.h` `I2C_NUM_0` bus (`SDA=8`, `SCL=9`, `400 kHz`) initialized once before `cluster_display::init()`, set `ESP_PANEL_BOARD_EXPANDER_SKIP_INIT_HOST (1)` for `CH422G`, and implemented a non-blocking single-shot `7Semi ADS1115` (`0x48`) driver (`Sampler` with mV deadband) wired into `main.cpp` on `CLUSTER_HAS_LCD` (plus `adc` serial CLI toggle; falls back cleanly to `SIM` if `ADS1115` is not attached).
- **`A1`–`A3`, `A9` (`src/ble_nav_service.cpp`):** Retries failed `NimBLEDevice::startAdvertising()` on disconnect from `tickTelemetry()` via `g_advRestartPending`; tracks `nimbleStarted` in `init()` and calls `NimBLEDevice::deinit(true)` before `vQueueDelete` in `cleanupInitFailure(bool)` while resetting counters/subscriptions at `init()` start; enforces `kMaxSubscribedPeers = 1` in `onConnect()`; guards `notify()` against Core 0/1 disconnect/reconnect races with `g_connGeneration`.
- **`A4` (`src/main.cpp`):** Added `Serial.setTxTimeoutMs(0)`, guarded non-critical heartbeat/flush/ADC logs with `if (Serial && Serial.availableForWrite() >= 64)`, and removed the `!g_bleReady` early return in `loop()` so serial CLI, `ADS1115` polling, and LCD updates keep running if BLE init fails.
- **`A5`–`A8` (`include/telemetry_scheduler.h`, `src/telemetry_scheduler.cpp`, `include/telemetry_protocol.h`, `src/telemetry_protocol.cpp`, `src/ble_nav_service.cpp`):** Preserved pending telemetry deltas across `onAllPeersDisconnected()`, added `onPeerSubscribed()` + `g_initialSyncPendingMask` for initial snapshot delivery on subscribe, split `lastTelAttemptMs_`/`hasTelAttempted_` and `lastBattAttemptMs_`/`hasBattAttempted_` (clearing expired cooldowns to prevent 49.7-day wraparound aliasing), excluded null callbacks from `deferred`, normalized/masked flags in `TelemetryScheduler::normalize()` and `telemetry_proto::encode()`, and updated `percentToMillivolts()`/`millivoltsToPercent()` for `emptyMv > fullMv` and `emptyMv == fullMv`.
- **`B3`, `B4`, `B6` (`src/cluster_display.cpp`):** Added 1–4 byte UTF-8 decoding with Latin-1/punctuation transliteration and single `'?'` fallback glyphs; switched to `configFrameBufferNumber(2)` + `getFrameBufferByIndex()` + `switchFrameBufferTo()` synced to an `IRAM_ATTR` VSYNC callback semaphore (`g_vsyncSem`, removing the redundant `768 KB` `g_canvas` `heap_caps_malloc`); added `new (std::nothrow)` + centralized `cleanupInit()` and bound display dimensions to `g_lcd->getFrameWidth()`/`getFrameHeight()`.

### Verification
- **Host C++ (`./tests/run_host_tests.sh`):** Passed (`telemetry_scheduler` `11/11`, `telemetry_protocol` `4/4`, `nav_protocol` `3/3`, `test_cluster_display` `4/4`, `ads1115` `2/2`).
- **PlatformIO Builds:**
  - `bench_esp32s3`: `SUCCESS` (`592,689 B` image, `RAM 10.3%`, `Flash 17.4%`).
  - `target_esp32s3_lcd5`: `SUCCESS` (`676,293 B` image, `RAM 10.7%`, `Flash 10.1%`).
- **Not run (requires user confirmation):** Hardware flash (`pio run -t upload`) and live `ADS1115`/`LCD`/`BLE` device check.

---

## Audit Fixes — Stage 3: Android BLE State Machine & OsmAnd Navigation Fixes (2026-12-03)

### Changes Applied (`C2`–`C10`, `D1`–`D3`, `D6`–`D7`)
- **`C2`, `C9` (`ClusterBleService.kt`, `AndroidBleAdapter.kt`):** Registered `BluetoothAdapter.ACTION_STATE_CHANGED` `BroadcastReceiver` in `ClusterBleService` (`onCreate()`/`onDestroy()`) to tear down the BLE link with `"Turn on Bluetooth to connect"` on `STATE_TURNING_OFF`/`STATE_OFF`; caught `IllegalStateException` in `AndroidBleTransport.startScan()`/`stopScan()`, used `as? BluetoothManager`, let `SecurityException` propagate from `connect()`, and guarded all `AndroidGattLink` operations with `if (closed)`.
- **`C3`, `C4`, `C5`, `C6`, `C7`, `C8`, `C10` (`BleGattQueue.kt`, `BleLink.kt`, `ClusterBleManager.kt`, `ClusterBleService.kt`):**
  - Added `fromRemoteCallback` to `WriteOutcome.Failed`/`DescriptorWriteOutcome.Failed`; gated `consecutiveTimeoutRecoveries` resets on `STATUS_SUCCESS` / matching timed-out `OpKind` (plus a 30 s `READY` stability window).
  - Converted `BleGattQueue.drainNext()` to an iterative `while` loop with `isDraining` guard and `IllegalArgumentException`/`IllegalStateException` catches; scheduled CCCD retries with 200 ms `clock.postDelayed` backoff cancelled on detach; scheduled timeout recovery scans with `1_000L * (1 shl (attempts - 1))` cancellable exponential backoff.
  - Returned `false` from `BleGattQueue.enqueue()` on synchronous dispatch failure, carried `NavFrame` in `BleLinkEvent.NavWriteFailed(frame, reason)`, and wired `NavStatePublisher.onNavWriteFailed(frame)` in `ClusterBleService` so failed sync/async writes set `pendingUnsentFrame = true`.
  - Clamped `onMtuChanged()` to `23..517`, gated `safeDiscoverServices()` on `phase == Phase.DISCOVERING && !discoveryStarted`, refreshed `ClusterBleManager` `statusMessage` on `MtuChanged` when `READY`, coalesced `Operation.ReadCharacteristic` by UUID (`"READ_$targetUuid"`), and emitted `NotificationsDegraded` when local notification prep fails.
- **`D1`–`D3`, `D6`–`D7` (`OsmAndAidlClient.kt`, `OsmAndTurnMapper.kt`, `NavSourceCoordinator.kt`):**
  - Required meaningful turn keys (`!nextType.isNullOrBlank() || (nextDist != null && nextDist >= 0)`) and `directionTurnType > 0` in `hasTurnInfo()`/`extractNavSample()`.
  - Scoped `DIRECTION_STALE_TTL_MS` expiration to `leftDistanceM <= 0` so highway straightaways do not drop `lastDirectionInfo`, and updated `OsmAndTurnMapper.toNavFrame()` to fall back to `STRAIGHT`/`NONE` instead of `ARRIVE` when `leftDistanceM > ARRIVAL_WINDOW_M`.
  - Returned `null` from `OsmAndTurnMapper.approachDistanceM()` when distance is unknown, required `prevApproachDistanceM in 1..ARRIVAL_WINDOW_M` (or `0` after positive distance) for arrival, and preserved `wasOsmAndNavigating` / `prevOsmAndApproachDistM` across transient `REROUTING` samples in `NavSourceCoordinator`.
  - Unregistered prior `navCallbackId` via `CountDownLatch` (`200 ms` wait) before unbinding on `connect(forceRebind = true)` (`POLISH-02`) and `teardownSession(unbindSynchronously = true)`, and called `unbindService()` when `context.bindService()` returns `false`.

### Verification
- **Android Gradle (`cd android && ./gradlew lintDebug testDebugUnitTest assembleDebug`):** `BUILD SUCCESSFUL`; `86/86` JVM unit tests passed across `11` suites (`0` skipped, `0` failed); `lintDebug` reported `0` errors (`56` warnings); `assembleDebug` succeeded.
- **Not run (requires user confirmation):** Live phone install (`adb install -r`) and 6-step phone smoke check on `I2404`.

---

## Audit Fixes — Stage 4: Tooling, Wire Parity, UI & Test Polish (2026-12-03)

### Changes Applied (`D5`, `A10`–`A11`, `POLISH-01`, `B7`–`B8`, `D8`–`D10`)
- **`D5` (`bridge-sync.sh`):** Added `MAX_DIFF_BYTES=102400` byte-cap truncation with secret/binary pathspec excludes on `git diff`, lowercased path/basename matching in `should_exclude_file()` with `*/secrets/*`, `local.properties`, `*.p8`, `*.pfx`, `id_rsa*`, and `*token*`, and replaced `grep -q $'\x00'` with `tr -d '\0' | wc -c` vs `wc -c` binary detection.
- **`A10` (`tests/run_host_tests.sh`):** Switched host test binaries from `/tmp/test_*` to a repo-local temporary directory (`mktemp -d "${PWD}/.host_test_bin.XXXXXX"`) cleaned up via `trap 'rm -rf "$BUILD_DIR"' EXIT`.
- **`A11`, `POLISH-01` (`include/nav_protocol.h`, `include/telemetry_protocol.h`, `include/ble_nav_service.h`, `src/ble_nav_service.cpp`, `src/main.cpp`):** Added `static_assert(std::is_trivially_copyable<...>::value)` for FreeRTOS queue structs (`NavState`, `TelemetryState`, `LinkEvent`, `NavErrorEvent`, `SubscribeEvent`, `NavUpdate`); replaced bare `NavState` queue items with `NavUpdate { state, from_disconnect }` and updated `pollNavUpdate()` / `main.cpp` so disconnect log/reset uses `from_disconnect` rather than `(IDLE && seq == 0)`.
- **`B7`, `B8` (`include/esp_panel_board_custom_conf.h`, `src/cluster_display.cpp`):** Enabled `ESP_PANEL_BOARD_BACKLIGHT_IDLE_OFF (1)` and deferred backlight turn-on until after the first `switchFrameBufferTo()` call; added `drawTextWrapped2Lines()` with `"..."` truncation for street names and tightened the footer format to `"ETA %um REM %u.%ukm RX %lu"`.
- **`D8` (`android/.../protocol/NavProtocol.kt`):** Required `frame.version == PROTOCOL_VERSION` and `maxAttPayloadBytes >= HEADER_SIZE` in `encode()`, and decoded UTF-8 streets with `CodingErrorAction.REPLACE` (`"?"`) to match firmware behavior.
- **`D9` (`android/.../ble/BlePermissions.kt`, `MainActivity.kt`, `activity_main.xml`):** Added `BlePermissions.isBluetoothEnabled(context)`, guarded `unbindService(serviceConnection)` against `IllegalArgumentException`, and initialized `btnRefreshTelemetry`, `btnSimStartPause`, `btnSimNext`, and `btnSimReset` with `android:enabled="false"`.
- **`D10` (`android/.../ui/ManeuverView.kt`, `sim/DemoRouteSimulator.kt`):** Added `onMeasure()` (`68dp` default via `resolveSize`) and smaller font scale (`0.21f`) for 2-digit roundabout exits; fixed `DemoRouteSimulator.startOrResume()` so a route whose first leg is already `ARRIVED` does not stay `running = true`.
- **Tests (`tests/test_nav_protocol.cpp`, `tests/test_cluster_display.cpp`, `NavProtocolTest.kt`, `DemoRouteSimulatorTest.kt`):** Added 60-byte street boundary & invalid-len checks, 2-line street wrap + ellipsis + `navStats` pixel/guard checks, `NavProtocol` invalid version/MTU/`CodingErrorAction.REPLACE` tests, and single-`ARRIVED`-leg simulator check.

### Verification
- **Host C++ (`./tests/run_host_tests.sh`):** `25/25` passed (`telemetry_scheduler` `11/11`, `telemetry_protocol` `4/4`, `nav_protocol` `3/3`, `test_cluster_display` `5/5`, `ads1115` `2/2`).
- **Syntax check (`bash -n bridge-sync.sh`):** Exited `0`.
- **PlatformIO Builds:** `bench_esp32s3` `SUCCESS` (`592,837 B` image); `target_esp32s3_lcd5` `SUCCESS` (`RAM 10.7%`, `Flash 10.1%`, `676,981 B` image).
- **Android Gradle (`cd android && ./gradlew lintDebug testDebugUnitTest assembleDebug`):** `BUILD SUCCESSFUL`; `90/90` JVM unit tests passed across `11` suites (`0` failed, `0` skipped); `lintDebug` `0` errors (`56` warnings); `assembleDebug` succeeded.
- **Not run (requires user confirmation):** ESP32 flashing (`pio run -t upload`), `adb install -r`, and live hardware/phone smoke tests.
