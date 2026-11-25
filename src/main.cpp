#include <Arduino.h>
#include <NimBLEDevice.h>

#include "ble_config.h"
#include "ble_nav_service.h"
#include "nav_protocol.h"

namespace {

uint32_t g_lastHeartbeatMs = 0;
nav_proto::NavState g_latestNav{};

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
            Serial.printf("[BLE] Client disconnected: %s (reason=0x%02X). Restarting advertising...\n",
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

} // namespace

void setup() {
    Serial.begin(115200);
    // Brief wait so USB-CDC hosts catch early boot logs without blocking standalone operation.
    const uint32_t startMs = millis();
    while (!Serial && (millis() - startMs) < 1500) {
        delay(10);
    }

    Serial.println();
    Serial.println("========================================");
    Serial.println("Instrument Cluster - BLE Step 2 Test");
    Serial.println("========================================");

    if (!ble_nav::init()) {
        Serial.println("[BLE] ERROR: Failed to initialize BLE Navigation service!");
        return;
    }

    Serial.printf("[BLE] Service UUID : %s\n", ble_cfg::kClusterServiceUuid);
    Serial.printf("[BLE] Nav Frame    : %s (%u..%uB, R/W/WNR)\n",
                  ble_cfg::kNavFrameCharUuid,
                  static_cast<unsigned>(nav_proto::kHeaderSize),
                  static_cast<unsigned>(nav_proto::kMaxFrameSize));
    Serial.printf("[BLE] Advertising started as '%s'\n", ble_cfg::kDeviceName);
    Serial.printf("[BLE] Address: %s | Preferred MTU: %u\n",
                  NimBLEDevice::getAddress().toString().c_str(),
                  ble_cfg::kPreferredMtu);

    g_lastHeartbeatMs = millis();
}

void loop() {
    ble_nav::LinkEvent linkEvt{};
    while (ble_nav::pollLinkEvent(linkEvt)) {
        logLinkEvent(linkEvt);
    }

    nav_proto::NavState nav{};
    if (ble_nav::pollNavUpdate(nav)) {
        g_latestNav = nav;
        logNavFrame(g_latestNav);
    }

    ble_nav::NavErrorEvent errEvt{};
    if (ble_nav::pollNavError(errEvt)) {
        Serial.printf("[NAV] ERROR: rejected write (len=%u, reason=%s)\n",
                      errEvt.len,
                      nav_proto::errorName(errEvt.error));
    }

    const uint32_t now = millis();
    if (now - g_lastHeartbeatMs >= ble_cfg::kHeartbeatIntervalMs) {
        g_lastHeartbeatMs = now;
        Serial.printf("[STATUS] uptime=%lus | peers=%u | adv=%s | nav=%s (%s, %lum, \"%s\") | rx_ok=%lu rx_err=%lu\n",
                      static_cast<unsigned long>(now / 1000),
                      ble_nav::connectedCount(),
                      ble_nav::isAdvertising() ? "yes" : "no",
                      nav_proto::statusName(g_latestNav.status),
                      nav_proto::maneuverName(g_latestNav.maneuver),
                      static_cast<unsigned long>(g_latestNav.dist_to_turn_m),
                      g_latestNav.street,
                      static_cast<unsigned long>(ble_nav::rxValidCount()),
                      static_cast<unsigned long>(ble_nav::rxErrorCount()));
    }

    delay(15);
}
