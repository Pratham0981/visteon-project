#include <Arduino.h>
#include <NimBLEDevice.h>
#include "ble_config.h"

namespace {

NimBLEServer* g_server = nullptr;
uint32_t g_lastHeartbeatMs = 0;

class ClusterServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
        Serial.printf("[BLE] Client connected: %s (handle=%u, itvl=%.2f ms, mtu=%u)\n",
                      connInfo.getAddress().toString().c_str(),
                      connInfo.getConnHandle(),
                      connInfo.getConnInterval() * 1.25f,
                      connInfo.getMTU());
    }

    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        Serial.printf("[BLE] Client disconnected: %s (reason=0x%02X). Restarting advertising...\n",
                      connInfo.getAddress().toString().c_str(),
                      reason);
        NimBLEDevice::startAdvertising();
    }

    void onMTUChange(uint16_t MTU, NimBLEConnInfo& connInfo) override {
        Serial.printf("[BLE] MTU updated: %u bytes (handle=%u)\n",
                      MTU,
                      connInfo.getConnHandle());
    }
};

ClusterServerCallbacks g_serverCallbacks;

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
    Serial.println("Instrument Cluster - BLE Step 1 Test");
    Serial.println("========================================");

    if (!NimBLEDevice::init(ble_cfg::kDeviceName)) {
        Serial.println("[BLE] ERROR: NimBLEDevice::init failed!");
        return;
    }

    NimBLEDevice::setMTU(ble_cfg::kPreferredMtu);

    g_server = NimBLEDevice::createServer();
    g_server->setCallbacks(&g_serverCallbacks);

    NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
    pAdvertising->setName(ble_cfg::kDeviceName);
    pAdvertising->enableScanResponse(true);

    if (pAdvertising->start()) {
        Serial.printf("[BLE] Advertising started as '%s'\n", ble_cfg::kDeviceName);
        Serial.printf("[BLE] Address: %s | Preferred MTU: %u\n",
                      NimBLEDevice::getAddress().toString().c_str(),
                      ble_cfg::kPreferredMtu);
    } else {
        Serial.println("[BLE] ERROR: Failed to start advertising!");
    }

    g_lastHeartbeatMs = millis();
}

void loop() {
    const uint32_t now = millis();
    if (now - g_lastHeartbeatMs >= ble_cfg::kHeartbeatIntervalMs) {
        g_lastHeartbeatMs = now;
        const size_t peers = g_server ? g_server->getConnectedCount() : 0;
        const bool adv = NimBLEDevice::getAdvertising()->isAdvertising();
        Serial.printf("[STATUS] uptime=%lus | peers=%u | advertising=%s\n",
                      static_cast<unsigned long>(now / 1000),
                      static_cast<unsigned>(peers),
                      adv ? "yes" : "no");
    }
    delay(50);
}
