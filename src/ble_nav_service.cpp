#include "ble_nav_service.h"

#include <NimBLEDevice.h>
#include <atomic>
#include <cstdio>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <freertos/task.h>

#include "ble_config.h"

namespace ble_nav {
namespace {

constexpr size_t kMaxSubscribedPeers = 8;

struct SubPeerList {
    uint16_t handles[kMaxSubscribedPeers]{};
    uint8_t count{0};
};

NimBLEServer* g_server = nullptr;
NimBLECharacteristic* g_telemetryChar = nullptr;
NimBLECharacteristic* g_battLevelChar = nullptr;

QueueHandle_t g_navQueue = nullptr;
QueueHandle_t g_errQueue = nullptr;
QueueHandle_t g_linkQueue = nullptr;
QueueHandle_t g_subQueue = nullptr;

std::atomic<uint32_t> g_rxValidCount{0};
std::atomic<uint32_t> g_rxErrorCount{0};
uint32_t g_txNotifyCount = 0;

portMUX_TYPE g_subMux = portMUX_INITIALIZER_UNLOCKED;
SubPeerList g_telemetrySubs{};
SubPeerList g_battSubs{};

telemetry_proto::TelemetryState g_currentTelemetry{};
telemetry_proto::TelemetryState g_lastNotified{};
uint32_t g_lastNotifyMs = 0;
bool g_hasNotified = false;
bool g_hasPendingNotify = false;

void setPeerSubscribedLocked(SubPeerList& list, uint16_t handle, bool enabled) {
    for (uint8_t i = 0; i < list.count; ++i) {
        if (list.handles[i] == handle) {
            if (!enabled) {
                list.handles[i] = list.handles[list.count - 1];
                --list.count;
            }
            return;
        }
    }
    if (enabled && list.count < kMaxSubscribedPeers) {
        list.handles[list.count++] = handle;
    }
}

void removePeerFromAllSubs(uint16_t handle) {
    taskENTER_CRITICAL(&g_subMux);
    setPeerSubscribedLocked(g_telemetrySubs, handle, false);
    setPeerSubscribedLocked(g_battSubs, handle, false);
    taskEXIT_CRITICAL(&g_subMux);
}

void snapshotSubscriptions(SubPeerList& outTel, SubPeerList& outBatt) {
    taskENTER_CRITICAL(&g_subMux);
    outTel = g_telemetrySubs;
    outBatt = g_battSubs;
    taskEXIT_CRITICAL(&g_subMux);
}

bool hasAnySubscribers() {
    taskENTER_CRITICAL(&g_subMux);
    const bool active = (g_telemetrySubs.count > 0 || g_battSubs.count > 0);
    taskEXIT_CRITICAL(&g_subMux);
    return active;
}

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
        (void)pServer;
        pushLinkEvent(LinkEventType::CONNECTED, connInfo);
    }

    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        (void)pServer;
        removePeerFromAllSubs(connInfo.getConnHandle());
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

class TelemetryCharCallbacks : public NimBLECharacteristicCallbacks {
    void onSubscribe(NimBLECharacteristic* pCharacteristic,
                     NimBLEConnInfo& connInfo,
                     uint16_t subValue) override {
        const bool notifyEnabled = (subValue & 0x01U) != 0;
        const bool isBattery = (pCharacteristic == g_battLevelChar);
        taskENTER_CRITICAL(&g_subMux);
        setPeerSubscribedLocked(isBattery ? g_battSubs : g_telemetrySubs,
                                connInfo.getConnHandle(),
                                notifyEnabled);
        taskEXIT_CRITICAL(&g_subMux);

        if (g_subQueue == nullptr) {
            return;
        }
        SubscribeEvent evt{};
        evt.target = isBattery ? TelemetryCharId::BATTERY_LEVEL
                               : TelemetryCharId::CLUSTER_TELEMETRY;
        evt.handle = connInfo.getConnHandle();
        evt.sub_value = subValue;
        xQueueSend(g_subQueue, &evt, 0);
    }
};

ClusterServerCallbacks g_serverCallbacks;
NavFrameCallbacks g_navCharCallbacks;
TelemetryCharCallbacks g_telemetryCharCallbacks;

void writeTelemetryAttributes(const telemetry_proto::TelemetryState& state, bool updateBattery) {
    if (g_telemetryChar != nullptr) {
        uint8_t frame[telemetry_proto::kFrameSize]{};
        const size_t len = telemetry_proto::encode(state, frame, sizeof(frame));
        g_telemetryChar->setValue(frame, len);
    }
    if (updateBattery && g_battLevelChar != nullptr) {
        const uint8_t battPct = telemetry_proto::clampPercent(state.batt_pct);
        g_battLevelChar->setValue(&battPct, 1);
    }
}

TelemetryNotifyStatus flushTelemetryNotify(uint32_t nowMs) {
    TelemetryNotifyStatus status{};
    if (g_currentTelemetry == g_lastNotified) {
        g_hasPendingNotify = false;
        return status;
    }

    if (connectedCount() == 0) {
        g_lastNotified = g_currentTelemetry;
        g_hasPendingNotify = false;
        return status;
    }

    SubPeerList telSubs{};
    SubPeerList battSubs{};
    snapshotSubscriptions(telSubs, battSubs);
    if (telSubs.count == 0 && battSubs.count == 0) {
        // Keep pending until a connected peer subscribes to CCCD or disconnects.
        g_hasPendingNotify = true;
        return status;
    }

    if (telSubs.count > 0 && g_telemetryChar != nullptr) {
        uint8_t frame[telemetry_proto::kFrameSize]{};
        const size_t len = telemetry_proto::encode(g_currentTelemetry, frame, sizeof(frame));
        for (uint8_t i = 0; i < telSubs.count; ++i) {
            if (g_telemetryChar->notify(frame, len, telSubs.handles[i])) {
                status.notified_telemetry = true;
                ++g_txNotifyCount;
            }
        }
    }

    if (g_currentTelemetry.batt_pct != g_lastNotified.batt_pct &&
        battSubs.count > 0 &&
        g_battLevelChar != nullptr) {
        const uint8_t battPct = telemetry_proto::clampPercent(g_currentTelemetry.batt_pct);
        for (uint8_t i = 0; i < battSubs.count; ++i) {
            if (g_battLevelChar->notify(&battPct, 1, battSubs.handles[i])) {
                status.notified_battery = true;
                ++g_txNotifyCount;
            }
        }
    }

    g_lastNotified = g_currentTelemetry;
    g_lastNotifyMs = nowMs;
    g_hasNotified = true;
    g_hasPendingNotify = false;
    return status;
}

} // namespace

bool init(const telemetry_proto::TelemetryState& initialTelemetry) {
    g_navQueue = xQueueCreate(1, sizeof(nav_proto::NavState));
    g_errQueue = xQueueCreate(1, sizeof(NavErrorEvent));
    g_linkQueue = xQueueCreate(8, sizeof(LinkEvent));
    g_subQueue = xQueueCreate(8, sizeof(SubscribeEvent));
    if (g_navQueue == nullptr || g_errQueue == nullptr ||
        g_linkQueue == nullptr || g_subQueue == nullptr) {
        if (g_navQueue != nullptr) { vQueueDelete(g_navQueue); g_navQueue = nullptr; }
        if (g_errQueue != nullptr) { vQueueDelete(g_errQueue); g_errQueue = nullptr; }
        if (g_linkQueue != nullptr) { vQueueDelete(g_linkQueue); g_linkQueue = nullptr; }
        if (g_subQueue != nullptr) { vQueueDelete(g_subQueue); g_subQueue = nullptr; }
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

    // 1. Custom Cluster Navigation & Telemetry Service
    NimBLEService* pClusterService = g_server->createService(ble_cfg::kClusterServiceUuid);
    if (pClusterService == nullptr) {
        return false;
    }

    NimBLECharacteristic* pNavChar = pClusterService->createCharacteristic(
        ble_cfg::kNavFrameCharUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR,
        nav_proto::kMaxFrameSize);
    if (pNavChar == nullptr) {
        return false;
    }

    NimBLEDescriptor* pNavDesc = pNavChar->createDescriptor("2901", NIMBLE_PROPERTY::READ, 32);
    if (pNavDesc != nullptr) {
        pNavDesc->setValue("Nav Frame");
    }

    uint8_t idleFrame[nav_proto::kHeaderSize]{};
    const size_t idleLen = nav_proto::encodeIdleFrame(idleFrame, sizeof(idleFrame));
    pNavChar->setValue(idleFrame, idleLen);
    pNavChar->setCallbacks(&g_navCharCallbacks);

    g_telemetryChar = pClusterService->createCharacteristic(
        ble_cfg::kTelemetryCharUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY,
        telemetry_proto::kFrameSize);
    if (g_telemetryChar == nullptr) {
        return false;
    }

    NimBLEDescriptor* pTelDesc = g_telemetryChar->createDescriptor("2901", NIMBLE_PROPERTY::READ, 32);
    if (pTelDesc != nullptr) {
        pTelDesc->setValue("Cluster Telemetry");
    }
    g_telemetryChar->setCallbacks(&g_telemetryCharCallbacks);

    // 2. Standard Bluetooth SIG Battery Service (0x180F / 0x2A19)
    NimBLEService* pBattService = g_server->createService(NimBLEUUID(ble_cfg::kBatteryServiceUuid16));
    if (pBattService == nullptr) {
        return false;
    }

    g_battLevelChar = pBattService->createCharacteristic(
        NimBLEUUID(ble_cfg::kBatteryLevelCharUuid16),
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY,
        1);
    if (g_battLevelChar == nullptr) {
        return false;
    }

    NimBLE2904* pBatt2904 = g_battLevelChar->create2904();
    if (pBatt2904 != nullptr) {
        pBatt2904->setFormat(NimBLE2904::FORMAT_UINT8);
        pBatt2904->setUnit(0x27AD); // percentage
    }
    g_battLevelChar->setCallbacks(&g_telemetryCharCallbacks);

    g_currentTelemetry = initialTelemetry;
    g_currentTelemetry.batt_pct = telemetry_proto::clampPercent(g_currentTelemetry.batt_pct);
    g_currentTelemetry.fuel_pct = telemetry_proto::clampPercent(g_currentTelemetry.fuel_pct);
    g_currentTelemetry.rsv = 0;
    g_lastNotified = g_currentTelemetry;
    g_hasNotified = false;
    g_hasPendingNotify = false;
    writeTelemetryAttributes(g_currentTelemetry, true);

    if (!g_server->start()) {
        return false;
    }

    NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
    if (pAdvertising == nullptr) {
        return false;
    }
    // Enable scan response before setName() so the device name moves to scan response
    // while both the 128-bit cluster UUID and 16-bit Battery Service UUID fit in legacy ADV.
    pAdvertising->enableScanResponse(true);
    if (!pAdvertising->addServiceUUID(ble_cfg::kClusterServiceUuid)) {
        return false;
    }
    if (!pAdvertising->addServiceUUID(NimBLEUUID(ble_cfg::kBatteryServiceUuid16))) {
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

bool pollSubscribeEvent(SubscribeEvent& out) {
    return g_subQueue != nullptr && xQueueReceive(g_subQueue, &out, 0) == pdTRUE;
}

TelemetryNotifyStatus updateTelemetry(const telemetry_proto::TelemetryState& next, uint32_t nowMs) {
    telemetry_proto::TelemetryState normalized = next;
    normalized.batt_pct = telemetry_proto::clampPercent(normalized.batt_pct);
    normalized.fuel_pct = telemetry_proto::clampPercent(normalized.fuel_pct);
    normalized.rsv = 0;

    TelemetryNotifyStatus status{};
    if (normalized != g_currentTelemetry) {
        const bool battPctChanged = (normalized.batt_pct != g_currentTelemetry.batt_pct);
        g_currentTelemetry = normalized;
        writeTelemetryAttributes(g_currentTelemetry, battPctChanged);
        status.value_changed = true;
    }

    if (g_currentTelemetry == g_lastNotified) {
        g_hasPendingNotify = false;
        return status;
    }

    if (connectedCount() == 0) {
        g_lastNotified = g_currentTelemetry;
        g_hasPendingNotify = false;
        return status;
    }

    if (!hasAnySubscribers()) {
        g_hasPendingNotify = true;
        return status;
    }

    if (!g_hasNotified || (nowMs - g_lastNotifyMs) >= ble_cfg::kTelemetryMinNotifyIntervalMs) {
        const TelemetryNotifyStatus flushStatus = flushTelemetryNotify(nowMs);
        status.notified_telemetry = flushStatus.notified_telemetry;
        status.notified_battery = flushStatus.notified_battery;
    } else {
        g_hasPendingNotify = true;
        status.deferred = true;
    }

    return status;
}

TelemetryNotifyStatus tickTelemetry(uint32_t nowMs) {
    if (!g_hasPendingNotify) {
        return TelemetryNotifyStatus{};
    }
    if (connectedCount() == 0) {
        g_lastNotified = g_currentTelemetry;
        g_hasPendingNotify = false;
        return TelemetryNotifyStatus{};
    }
    if (g_hasNotified && (nowMs - g_lastNotifyMs) < ble_cfg::kTelemetryMinNotifyIntervalMs) {
        return TelemetryNotifyStatus{};
    }
    return flushTelemetryNotify(nowMs);
}

const telemetry_proto::TelemetryState& currentTelemetry() {
    return g_currentTelemetry;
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

uint32_t txNotifyCount() {
    return g_txNotifyCount;
}

} // namespace ble_nav
