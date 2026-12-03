#include <Arduino.h>
#include <NimBLEDevice.h>
#include <cctype>
#include <cerrno>
#include <cstdlib>
#include <cstring>

#include "ble_config.h"
#include "ble_nav_service.h"
#include "cluster_display.h"
#include "nav_protocol.h"
#include "telemetry_protocol.h"
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
#include "ads1115.h"
#include "i2c_bus.h"
#endif

namespace {

constexpr size_t kSerialCmdBufSize = 64;

uint32_t g_lastHeartbeatMs = 0;
nav_proto::NavState g_latestNav{};
char g_cmdBuf[kSerialCmdBufSize]{};
size_t g_cmdLen = 0;
bool g_cmdOverflow = false;
bool g_bleReady = false;
char g_bleMacStr[24]{};
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
bool g_adcActive = false;
#endif

void syncDisplay(bool force = false) {
    if (!cluster_display::isReady()) {
        return;
    }
    cluster_display::ViewState view{};
    view.ble_ready = g_bleReady;
    view.ble_connected = g_bleReady && (ble_nav::connectedCount() > 0);
    view.advertising = g_bleReady && ble_nav::isAdvertising();
    std::snprintf(view.device_name, sizeof(view.device_name), "%s", ble_cfg::kDeviceName);
    std::snprintf(view.mac_addr, sizeof(view.mac_addr), "%s", g_bleMacStr);
    view.nav = g_latestNav;
    view.tel = ble_nav::currentTelemetry();
    view.rx_ok = g_bleReady ? ble_nav::rxValidCount() : 0U;
    view.tx_ntf = g_bleReady ? ble_nav::txNotifyCount() : 0U;
    cluster_display::render(view, force);
}

void logLinkEvent(const ble_nav::LinkEvent& evt) {
    switch (evt.type) {
        case ble_nav::LinkEventType::CONNECTED:
            Serial.printf("[BLE] Client connected: %s (handle=%u, itvl=%.2f ms, mtu=%u)\n",
                          evt.addr,
                          evt.handle,
                          evt.conn_interval * 1.25f,
                          evt.mtu);
            break;
        case ble_nav::LinkEventType::DISCONNECTED:
            Serial.printf("[BLE] Client disconnected: %s (reason=0x%X). Restarting advertising...\n",
                          evt.addr,
                          evt.reason);
            break;
        case ble_nav::LinkEventType::MTU_UPDATED:
            Serial.printf("[BLE] MTU updated: %u bytes (handle=%u)\n",
                          evt.mtu,
                          evt.handle);
            break;
    }
}

void logSubscribeEvent(const ble_nav::SubscribeEvent& evt) {
    const char* targetName = (evt.target == ble_nav::TelemetryCharId::BATTERY_LEVEL)
                                 ? "Battery Level (0x2A19)"
                                 : "Cluster Telemetry";
    const char* mode = "OFF";
    if (evt.sub_value == 1) {
        mode = "NOTIFY";
    } else if (evt.sub_value == 2) {
        mode = "INDICATE";
    } else if (evt.sub_value == 3) {
        mode = "NOTIFY+INDICATE";
    }
    Serial.printf("[BLE] Subscribed: %s -> %s (handle=%u)\n",
                  targetName,
                  mode,
                  evt.handle);
}

void logNavFrame(const nav_proto::NavState& nav) {
    const unsigned remWhole = nav.rem_dist_100m / 10U;
    const unsigned remFrac = nav.rem_dist_100m % 10U;
    Serial.printf("[NAV] seq=%u | status=%s | maneuver=%s | exit=%u | dist=%lu m | eta=%u min | rem=%u.%u km | street=\"%s\"\n",
                  nav.seq,
                  nav_proto::statusName(nav.status),
                  nav_proto::maneuverName(nav.maneuver),
                  nav.roundabout_exit,
                  static_cast<unsigned long>(nav.dist_to_turn_m),
                  nav.eta_min,
                  remWhole,
                  remFrac,
                  nav.street);
}

void logTelemetry(const char* prefix,
                  const telemetry_proto::TelemetryState& tel,
                  const ble_nav::TelemetryNotifyStatus* ntfStatus = nullptr) {
    char flagStr[32]{};
    telemetry_proto::formatFlags(tel.flags, flagStr, sizeof(flagStr));

    if (ntfStatus == nullptr) {
        Serial.printf("[TEL] %s: batt=%u%% (%u mV) | fuel=%u%% (%u mV) | flags=0x%02X [%s]\n",
                      prefix,
                      tel.batt_pct,
                      tel.batt_mv,
                      tel.fuel_pct,
                      tel.fuel_mv,
                      tel.flags,
                      flagStr);
        return;
    }

    const char* ntfNote = "no-change";
    if (ntfStatus->notified_telemetry && ntfStatus->notified_battery) {
        ntfNote = ntfStatus->deferred ? "notify(tel+batt)+queued(<=1Hz)" : "notify(tel+batt)";
    } else if (ntfStatus->notified_telemetry) {
        ntfNote = ntfStatus->deferred ? "notify(tel)+queued(<=1Hz)" : "notify(tel)";
    } else if (ntfStatus->notified_battery) {
        ntfNote = ntfStatus->deferred ? "notify(batt)+queued(<=1Hz)" : "notify(batt)";
    } else if (ntfStatus->deferred) {
        ntfNote = "queued(<=1Hz)";
    } else if (ntfStatus->value_changed) {
        ntfNote = (ble_nav::connectedCount() == 0) ? "stored(no-peer)" : "stored(no-sub)";
    }

    Serial.printf("[TEL] %s: batt=%u%% (%u mV) | fuel=%u%% (%u mV) | flags=0x%02X [%s] -> %s\n",
                  prefix,
                  tel.batt_pct,
                  tel.batt_mv,
                  tel.fuel_pct,
                  tel.fuel_mv,
                  tel.flags,
                  flagStr,
                  ntfNote);
}

void printStatusSnapshot() {
    const uint32_t now = millis();
    const telemetry_proto::TelemetryState& tel = ble_nav::currentTelemetry();
    Serial.printf("[STATUS] uptime=%lus | peers=%u | adv=%s | nav=%s (%s, %lum, \"%s\") | batt=%u%% (%umV) fuel=%u%% (%umV) flags=0x%02X | rx_ok=%lu rx_err=%lu tx_ntf=%lu\n",
                  static_cast<unsigned long>(now / 1000),
                  ble_nav::connectedCount(),
                  ble_nav::isAdvertising() ? "yes" : "no",
                  nav_proto::statusName(g_latestNav.status),
                  nav_proto::maneuverName(g_latestNav.maneuver),
                  static_cast<unsigned long>(g_latestNav.dist_to_turn_m),
                  g_latestNav.street,
                  tel.batt_pct,
                  tel.batt_mv,
                  tel.fuel_pct,
                  tel.fuel_mv,
                  tel.flags,
                  static_cast<unsigned long>(ble_nav::rxValidCount()),
                  static_cast<unsigned long>(ble_nav::rxErrorCount()),
                  static_cast<unsigned long>(ble_nav::txNotifyCount()));
}

void printHelp() {
    Serial.println("[CMD] Telemetry Serial Commands:");
    Serial.println("  batt <0..100>          - Set battery % (maps 11000..12800 mV)");
    Serial.println("  fuel <0..100>          - Set fuel % (maps 500..4500 mV)");
    Serial.println("  set <batt%> <fuel%>    - Set both battery % and fuel %");
    Serial.println("  bmv <0..65535>         - Set battery mV directly");
    Serial.println("  fmv <0..65535>         - Set fuel mV directly");
    Serial.println("  preset <full|ok|low|crit> - Apply quick test preset");
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
    Serial.println("  adc                    - Switch back to live ADS1115 ADC reads (if present)");
#endif
    Serial.println("  status                 - Print full BLE/Nav/Telemetry snapshot");
    Serial.println("  help                   - Show this command list");
}

bool parseUint32Strict(const char* token, uint32_t maxVal, uint32_t& out) {
    if (token == nullptr || *token == '\0') {
        return false;
    }
    for (const char* p = token; *p != '\0'; ++p) {
        if (!std::isdigit(static_cast<unsigned char>(*p))) {
            return false;
        }
    }
    errno = 0;
    char* endPtr = nullptr;
    const unsigned long val = std::strtoul(token, &endPtr, 10);
    if (errno == ERANGE || endPtr == token || *endPtr != '\0' || val > maxVal) {
        return false;
    }
    out = static_cast<uint32_t>(val);
    return true;
}

void applyTelemetryUpdate(const telemetry_proto::TelemetryState& next) {
    const ble_nav::TelemetryNotifyStatus status = ble_nav::updateTelemetry(next, millis());
    logTelemetry("Update", ble_nav::currentTelemetry(), &status);
}

bool applyPreset(const char* name, telemetry_proto::TelemetryState& next) {
    if (std::strcmp(name, "full") == 0) {
        telemetry_proto::setBatteryPercent(next, 100, true);
        telemetry_proto::setFuelPercent(next, 100, true);
        return true;
    }
    if (std::strcmp(name, "ok") == 0) {
        telemetry_proto::setBatteryPercent(next, 85, true);
        telemetry_proto::setFuelPercent(next, 72, true);
        return true;
    }
    if (std::strcmp(name, "low") == 0) {
        telemetry_proto::setBatteryPercent(next, 18, true);
        telemetry_proto::setFuelPercent(next, 14, true);
        return true;
    }
    if (std::strcmp(name, "crit") == 0) {
        telemetry_proto::setBatteryPercent(next, 5, true);
        telemetry_proto::setFuelPercent(next, 3, true);
        return true;
    }
    return false;
}

void handleSerialCommand(char* line) {
    char* savePtr = nullptr;
    const char* cmd = strtok_r(line, " \t", &savePtr);
    if (cmd == nullptr) {
        return;
    }

    for (char* p = const_cast<char*>(cmd); *p != '\0'; ++p) {
        *p = static_cast<char>(std::tolower(static_cast<unsigned char>(*p)));
    }

    const char* arg1 = strtok_r(nullptr, " \t", &savePtr);
    const char* arg2 = strtok_r(nullptr, " \t", &savePtr);
    const char* extra = strtok_r(nullptr, " \t", &savePtr);

    if (std::strcmp(cmd, "help") == 0 || std::strcmp(cmd, "?") == 0) {
        if (arg1 != nullptr) {
            Serial.println("[CMD] Usage: help");
            return;
        }
        printHelp();
        return;
    }

    if (std::strcmp(cmd, "status") == 0 || std::strcmp(cmd, "s") == 0) {
        if (arg1 != nullptr) {
            Serial.println("[CMD] Usage: status");
            return;
        }
        printStatusSnapshot();
        return;
    }

    telemetry_proto::TelemetryState next = ble_nav::currentTelemetry();

    if (std::strcmp(cmd, "batt") == 0 || std::strcmp(cmd, "b") == 0) {
        uint32_t pct = 0;
        if (arg2 != nullptr || !parseUint32Strict(arg1, 100, pct)) {
            Serial.println("[CMD] Usage: batt <0..100>");
            return;
        }
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
        g_adcActive = false;
#endif
        telemetry_proto::setBatteryPercent(next, static_cast<uint16_t>(pct), true);
        applyTelemetryUpdate(next);
        return;
    }

    if (std::strcmp(cmd, "fuel") == 0 || std::strcmp(cmd, "f") == 0) {
        uint32_t pct = 0;
        if (arg2 != nullptr || !parseUint32Strict(arg1, 100, pct)) {
            Serial.println("[CMD] Usage: fuel <0..100>");
            return;
        }
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
        g_adcActive = false;
#endif
        telemetry_proto::setFuelPercent(next, static_cast<uint16_t>(pct), true);
        applyTelemetryUpdate(next);
        return;
    }

    if (std::strcmp(cmd, "set") == 0) {
        uint32_t battPct = 0;
        uint32_t fuelPct = 0;
        if (extra != nullptr || !parseUint32Strict(arg1, 100, battPct) || !parseUint32Strict(arg2, 100, fuelPct)) {
            Serial.println("[CMD] Usage: set <batt_pct 0..100> <fuel_pct 0..100>");
            return;
        }
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
        g_adcActive = false;
#endif
        telemetry_proto::setBatteryPercent(next, static_cast<uint16_t>(battPct), true);
        telemetry_proto::setFuelPercent(next, static_cast<uint16_t>(fuelPct), true);
        applyTelemetryUpdate(next);
        return;
    }

    if (std::strcmp(cmd, "bmv") == 0) {
        uint32_t mv = 0;
        if (arg2 != nullptr || !parseUint32Strict(arg1, 65535, mv)) {
            Serial.println("[CMD] Usage: bmv <0..65535>");
            return;
        }
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
        g_adcActive = false;
#endif
        telemetry_proto::setBatteryMillivolts(next, static_cast<uint16_t>(mv), true);
        applyTelemetryUpdate(next);
        return;
    }

    if (std::strcmp(cmd, "fmv") == 0) {
        uint32_t mv = 0;
        if (arg2 != nullptr || !parseUint32Strict(arg1, 65535, mv)) {
            Serial.println("[CMD] Usage: fmv <0..65535>");
            return;
        }
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
        g_adcActive = false;
#endif
        telemetry_proto::setFuelMillivolts(next, static_cast<uint16_t>(mv), true);
        applyTelemetryUpdate(next);
        return;
    }

    if (std::strcmp(cmd, "preset") == 0 || std::strcmp(cmd, "p") == 0) {
        if (arg1 == nullptr || arg2 != nullptr) {
            Serial.println("[CMD] Usage: preset <full|ok|low|crit>");
            return;
        }
        for (char* p = const_cast<char*>(arg1); *p != '\0'; ++p) {
            *p = static_cast<char>(std::tolower(static_cast<unsigned char>(*p)));
        }
        if (!applyPreset(arg1, next)) {
            Serial.println("[CMD] Unknown preset. Use: full, ok, low, crit");
            return;
        }
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
        g_adcActive = false;
#endif
        applyTelemetryUpdate(next);
        return;
    }

#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
    if (std::strcmp(cmd, "adc") == 0) {
        if (arg1 != nullptr) {
            Serial.println("[CMD] Usage: adc");
            return;
        }
        if (!ads1115::isPresent()) {
            Serial.println("[ADC] ADS1115 not detected on I2C0 (0x48); staying in SIM mode.");
            return;
        }
        g_adcActive = true;
        Serial.println("[ADC] Live ADS1115 sampling enabled.");
        return;
    }
#endif

    Serial.printf("[CMD] Unknown command '%s'. Type 'help' for options.\n", cmd);
}

void pollSerialCommands() {
    size_t bytesRead = 0;
    while (bytesRead < kSerialCmdBufSize && Serial.available() > 0) {
        const int raw = Serial.read();
        if (raw < 0) {
            break;
        }
        ++bytesRead;
        const unsigned char uc = static_cast<unsigned char>(raw);
        if (uc == '\r' || uc == '\n') {
            if (g_cmdOverflow) {
                Serial.printf("[CMD] Command too long (max %u chars); ignored.\n",
                              static_cast<unsigned>(kSerialCmdBufSize - 1));
                g_cmdLen = 0;
                g_cmdOverflow = false;
            } else if (g_cmdLen > 0) {
                g_cmdBuf[g_cmdLen] = '\0';
                Serial.printf("[CMD] > %s\n", g_cmdBuf);
                handleSerialCommand(g_cmdBuf);
                g_cmdLen = 0;
            }
            continue;
        }
        if (uc == '\b' || uc == 0x7FU) {
            if (!g_cmdOverflow && g_cmdLen > 0) {
                --g_cmdLen;
            }
            continue;
        }
        if (uc < 0x20U || uc >= 0x7FU) {
            continue;
        }
        if (g_cmdLen < (kSerialCmdBufSize - 1)) {
            g_cmdBuf[g_cmdLen++] = static_cast<char>(uc);
        } else {
            g_cmdOverflow = true;
        }
    }
}

} // namespace

void setup() {
    Serial.begin(115200);
    Serial.setTxTimeoutMs(0);
    // Brief wait so USB-CDC hosts catch early boot logs without blocking standalone operation.
    const uint32_t startMs = millis();
    while (!Serial && (millis() - startMs) < 1500) {
        delay(10);
    }

    Serial.println();
    Serial.println("========================================");
#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
    Serial.println("Instrument Cluster - BLE + LCD Target");
#else
    Serial.println("Instrument Cluster - BLE Subsystem");
#endif
    Serial.println("========================================");

#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
    if (!i2c_bus::init()) {
        Serial.println("[I2C] WARNING: Failed to initialize shared I2C0 bus.");
    } else if (ads1115::init()) {
        g_adcActive = true;
        Serial.println("[ADC] Detected 7Semi ADS1115 at 0x48 on I2C0.");
    } else {
        Serial.println("[ADC] ADS1115 not detected at 0x48; using SIM telemetry.");
    }
#endif

    if (!cluster_display::init()) {
        Serial.println("[LCD] WARNING: Display initialization failed; continuing BLE-only.");
    }

    telemetry_proto::TelemetryState initialTel{};
    telemetry_proto::setBatteryPercent(initialTel, 85, true);
    telemetry_proto::setFuelPercent(initialTel, 72, true);

    g_bleReady = ble_nav::init(initialTel);
    if (!g_bleReady) {
        Serial.println("[BLE] ERROR: Failed to initialize BLE Navigation & Telemetry service!");
    } else {
        std::snprintf(g_bleMacStr, sizeof(g_bleMacStr), "%s", NimBLEDevice::getAddress().toString().c_str());

        Serial.printf("[BLE] Service UUID : %s\n", ble_cfg::kClusterServiceUuid);
        Serial.printf("[BLE] Nav Frame    : %s (%u..%uB, R/W/WNR)\n",
                      ble_cfg::kNavFrameCharUuid,
                      static_cast<unsigned>(nav_proto::kHeaderSize),
                      static_cast<unsigned>(nav_proto::kMaxFrameSize));
        Serial.printf("[BLE] Telemetry    : %s (%uB, R/N)\n",
                      ble_cfg::kTelemetryCharUuid,
                      static_cast<unsigned>(telemetry_proto::kFrameSize));
        Serial.printf("[BLE] Battery Svc  : 0x%04X / 0x%04X (1B, R/N)\n",
                      ble_cfg::kBatteryServiceUuid16,
                      ble_cfg::kBatteryLevelCharUuid16);
        Serial.printf("[BLE] Advertising started as '%s'\n", ble_cfg::kDeviceName);
        Serial.printf("[BLE] Address: %s | Preferred MTU: %u\n",
                      g_bleMacStr,
                      ble_cfg::kPreferredMtu);
        logTelemetry("Initial", ble_nav::currentTelemetry());
    }
    Serial.println("[CMD] Ready. Type 'help' for serial telemetry triggers (e.g. 'batt 45', 'fuel 12', 'preset low').");

    syncDisplay(true);
    g_lastHeartbeatMs = millis();
}

void loop() {
    if (g_bleReady) {
        ble_nav::LinkEvent linkEvt{};
        while (ble_nav::pollLinkEvent(linkEvt)) {
            logLinkEvent(linkEvt);
        }

        ble_nav::SubscribeEvent subEvt{};
        while (ble_nav::pollSubscribeEvent(subEvt)) {
            logSubscribeEvent(subEvt);
        }

        nav_proto::NavState nav{};
        if (ble_nav::pollNavUpdate(nav)) {
            const bool wasActive = (g_latestNav.status != nav_proto::NavStatus::IDLE);
            g_latestNav = nav;
            if (nav.status == nav_proto::NavStatus::IDLE && nav.seq == 0) {
                if (wasActive) {
                    Serial.println("[NAV] Peer disconnected; NavState reset to IDLE");
                }
            } else {
                logNavFrame(g_latestNav);
            }
        }

        ble_nav::NavErrorEvent errEvt{};
        if (ble_nav::pollNavError(errEvt)) {
            Serial.printf("[NAV] ERROR: rejected write (len=%u, reason=%s)\n",
                          errEvt.len,
                          nav_proto::errorName(errEvt.error));
        }
    }

    pollSerialCommands();

    const uint32_t now = millis();

#if defined(CLUSTER_HAS_LCD) && CLUSTER_HAS_LCD
    if (g_adcActive) {
        uint16_t battMv = 0;
        uint16_t fuelMv = 0;
        if (ads1115::poll(now, battMv, fuelMv)) {
            telemetry_proto::TelemetryState next = ble_nav::currentTelemetry();
            telemetry_proto::setBatteryMillivolts(next, battMv, false);
            telemetry_proto::setFuelMillivolts(next, fuelMv, false);
            const ble_nav::TelemetryNotifyStatus adcStatus = ble_nav::updateTelemetry(next, now);
            if (Serial && Serial.availableForWrite() >= 64) {
                logTelemetry("ADC", ble_nav::currentTelemetry(), &adcStatus);
            }
        }
    }
#endif

    if (g_bleReady) {
        const ble_nav::TelemetryNotifyStatus flushStatus = ble_nav::tickTelemetry(now);
        if ((flushStatus.notified_telemetry || flushStatus.notified_battery) &&
            Serial && Serial.availableForWrite() >= 64) {
            logTelemetry("Flushed", ble_nav::currentTelemetry(), &flushStatus);
        }
    }

    if (now - g_lastHeartbeatMs >= ble_cfg::kHeartbeatIntervalMs) {
        g_lastHeartbeatMs = now;
        if (Serial && Serial.availableForWrite() >= 64) {
            printStatusSnapshot();
        }
    }

    syncDisplay();

    delay(15);
}
