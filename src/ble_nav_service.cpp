#include "ble_nav_service.h"

#include <NimBLEDevice.h>
#include <atomic>
#include <cstdio>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>

#include "ble_config.h"

namespace ble_nav {
namespace {

NimBLEServer* g_server = nullptr;
QueueHandle_t g_navQueue = nullptr;
QueueHandle_t g_errQueue = nullptr;
QueueHandle_t g_linkQueue = nullptr;

std::atomic<uint32_t> g_rxValidCount{0};
std::atomic<uint32_t> g_rxErrorCount{0};

void pushLinkEvent(LinkEventType type, const NimBLEConnInfo& connInfo, int reason = 0) {
    if (g_linkQueue == nullptr) {
        return;
    }
    LinkEvent evt{};
    evt.type = type;
    evt.handle = connInfo.getConnHandle();
    evt.mtu = connInfo.getMTU();
    evt.conn_interval = connInfo.getConnInterval();
    evt.reason = reason;
    std::snprintf(evt.addr, sizeof(evt.addr), "%s", connInfo.getAddress().toString().c_str());
    xQueueSend(g_linkQueue, &evt, 0);
}

class ClusterServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
        pushLinkEvent(LinkEventType::CONNECTED, connInfo);
    }

    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        pushLinkEvent(LinkEventType::DISCONNECTED, connInfo, reason);
        NimBLEDevice::startAdvertising();
    }

    void onMTUChange(uint16_t MTU, NimBLEConnInfo& connInfo) override {
        (void)MTU;
        pushLinkEvent(LinkEventType::MTU_UPDATED, connInfo);
    }
};

class NavFrameCallbacks : public NimBLECharacteristicCallbacks {
    // Runs inside NimBLE host_task (Core 0, 4 KB stack): validate and hand off
    // via a 1-slot overwrite mailbox without Serial I/O or UI blocking.
    void onWrite(NimBLECharacteristic* pCharacteristic, NimBLEConnInfo& connInfo) override {
        (void)connInfo;
        const NimBLEAttValue val = pCharacteristic->getValue();
        nav_proto::NavState frame{};
        const nav_proto::DecodeError err = nav_proto::decode(val.data(), val.size(), frame);

        if (err == nav_proto::DecodeError::OK) {
            g_rxValidCount.fetch_add(1, std::memory_order_relaxed);
            if (g_navQueue != nullptr) {
                xQueueOverwrite(g_navQueue, &frame);
            }
            return;
        }

        g_rxErrorCount.fetch_add(1, std::memory_order_relaxed);
        if (g_errQueue != nullptr) {
            NavErrorEvent errEvt{};
            errEvt.error = err;
            errEvt.len = static_cast<uint16_t>(val.size());
            xQueueOverwrite(g_errQueue, &errEvt);
        }
    }
};

ClusterServerCallbacks g_serverCallbacks;
NavFrameCallbacks g_navCharCallbacks;

} // namespace

bool init() {
    g_navQueue = xQueueCreate(1, sizeof(nav_proto::NavState));
    g_errQueue = xQueueCreate(1, sizeof(NavErrorEvent));
    g_linkQueue = xQueueCreate(8, sizeof(LinkEvent));
    if (g_navQueue == nullptr || g_errQueue == nullptr || g_linkQueue == nullptr) {
        return false;
    }

    if (!NimBLEDevice::init(ble_cfg::kDeviceName)) {
        return false;
    }
    NimBLEDevice::setMTU(ble_cfg::kPreferredMtu);

    g_server = NimBLEDevice::createServer();
    if (g_server == nullptr) {
        return false;
    }
    g_server->setCallbacks(&g_serverCallbacks, false);

    NimBLEService* pService = g_server->createService(ble_cfg::kClusterServiceUuid);
    if (pService == nullptr) {
        return false;
    }

    NimBLECharacteristic* pNavChar = pService->createCharacteristic(
        ble_cfg::kNavFrameCharUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR,
        nav_proto::kMaxFrameSize);
    if (pNavChar == nullptr) {
        return false;
    }

    NimBLEDescriptor* pDesc = pNavChar->createDescriptor("2901", NIMBLE_PROPERTY::READ, 32);
    if (pDesc != nullptr) {
        pDesc->setValue("Nav Frame");
    }

    uint8_t idleFrame[nav_proto::kHeaderSize]{};
    const size_t idleLen = nav_proto::encodeIdleFrame(idleFrame, sizeof(idleFrame));
    pNavChar->setValue(idleFrame, idleLen);
    pNavChar->setCallbacks(&g_navCharCallbacks);

    if (!g_server->start()) {
        return false;
    }

    NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
    if (pAdvertising == nullptr) {
        return false;
    }
    // Enable scan response before setName() so the device name moves to scan response
    // alongside the 128-bit service UUID in the 31-byte legacy ADV packet.
    pAdvertising->enableScanResponse(true);
    if (!pAdvertising->addServiceUUID(ble_cfg::kClusterServiceUuid)) {
        return false;
    }
    if (!pAdvertising->setName(ble_cfg::kDeviceName)) {
        return false;
    }

    return pAdvertising->start();
}

bool pollNavUpdate(nav_proto::NavState& out) {
    return g_navQueue != nullptr && xQueueReceive(g_navQueue, &out, 0) == pdTRUE;
}

bool pollLinkEvent(LinkEvent& out) {
    return g_linkQueue != nullptr && xQueueReceive(g_linkQueue, &out, 0) == pdTRUE;
}

bool pollNavError(NavErrorEvent& out) {
    return g_errQueue != nullptr && xQueueReceive(g_errQueue, &out, 0) == pdTRUE;
}

uint8_t connectedCount() {
    return g_server != nullptr ? g_server->getConnectedCount() : 0;
}

bool isAdvertising() {
    NimBLEAdvertising* pAdv = NimBLEDevice::getAdvertising();
    return pAdv != nullptr && pAdv->isAdvertising();
}

uint32_t rxValidCount() {
    return g_rxValidCount.load(std::memory_order_relaxed);
}

uint32_t rxErrorCount() {
    return g_rxErrorCount.load(std::memory_order_relaxed);
}

} // namespace ble_nav
