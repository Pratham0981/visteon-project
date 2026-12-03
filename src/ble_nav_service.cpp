#include "ble_nav_service.h"

#include <NimBLEDevice.h>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <freertos/task.h>

#include "ble_config.h"
#include "telemetry_scheduler.h"

namespace ble_nav {
namespace {

// Single-companion-phone policy: only one peer is connected/subscribed at a time
// (advertising restarts solely when connectedCount drops to 0).
constexpr size_t kMaxSubscribedPeers = 1;
constexpr uint8_t kSyncBitTelemetry = 1U << 0;
constexpr uint8_t kSyncBitBattery = 1U << 1;

struct SubPeerList {
    uint16_t handles[kMaxSubscribedPeers]{};
    uint8_t count{0};
};

NimBLEServer* g_server = nullptr;
NimBLECharacteristic* g_navChar = nullptr;
NimBLECharacteristic* g_telemetryChar = nullptr;
NimBLECharacteristic* g_battLevelChar = nullptr;

QueueHandle_t g_navQueue = nullptr;
QueueHandle_t g_errQueue = nullptr;
QueueHandle_t g_linkQueue = nullptr;
QueueHandle_t g_subQueue = nullptr;

std::atomic<uint32_t> g_rxValidCount{0};
std::atomic<uint32_t> g_rxErrorCount{0};
std::atomic<uint32_t> g_txNotifyCount{0};
std::atomic<uint32_t> g_zeroPeerEpoch{0};
std::atomic<uint32_t> g_connGeneration{0};
std::atomic<uint8_t> g_initialSyncPendingMask{0};
std::atomic<bool> g_advRestartPending{false};
uint32_t g_lastHandledZeroPeerEpoch = 0;

// Owned strictly by Core 0 (init + NimBLE callbacks) so malformed writes or
// disconnects never leave corrupt bytes in g_navChar or race across cores.
uint8_t g_lastValidNavRaw[nav_proto::kMaxFrameSize]{};
size_t g_lastValidNavLen = 0;

portMUX_TYPE g_subMux = portMUX_INITIALIZER_UNLOCKED;
SubPeerList g_telemetrySubs{};
SubPeerList g_battSubs{};

telemetry_sched::TelemetryScheduler g_scheduler{};

void clearSubscriptions() {
    taskENTER_CRITICAL(&g_subMux);
    g_telemetrySubs = {};
    g_battSubs = {};
    taskEXIT_CRITICAL(&g_subMux);
}

void resetLastValidNavRawToIdle() {
    g_lastValidNavLen =
        nav_proto::encodeIdleFrame(g_lastValidNavRaw, sizeof(g_lastValidNavRaw));
}

void cleanupInitFailure(bool deinitNimble) {
    if (deinitNimble) {
        NimBLEAdvertising* pAdv = NimBLEDevice::getAdvertising();
        if (pAdv != nullptr && pAdv->isAdvertising()) {
            pAdv->stop();
        }
        NimBLEDevice::deinit(true);
    }
    if (g_navQueue != nullptr) {
        vQueueDelete(g_navQueue);
        g_navQueue = nullptr;
    }
    if (g_errQueue != nullptr) {
        vQueueDelete(g_errQueue);
        g_errQueue = nullptr;
    }
    if (g_linkQueue != nullptr) {
        vQueueDelete(g_linkQueue);
        g_linkQueue = nullptr;
    }
    if (g_subQueue != nullptr) {
        vQueueDelete(g_subQueue);
        g_subQueue = nullptr;
    }
    clearSubscriptions();
    g_server = nullptr;
    g_navChar = nullptr;
    g_telemetryChar = nullptr;
    g_battLevelChar = nullptr;
}

void syncZeroPeerEpoch() {
    const uint32_t epoch = g_zeroPeerEpoch.load(std::memory_order_acquire);
    if (epoch != g_lastHandledZeroPeerEpoch) {
        g_lastHandledZeroPeerEpoch = epoch;
        g_scheduler.onAllPeersDisconnected();
    }
}

void syncInitialSubscribeMask() {
    const uint8_t mask = g_initialSyncPendingMask.exchange(0, std::memory_order_acq_rel);
    if (mask != 0U) {
        g_scheduler.onPeerSubscribed((mask & kSyncBitTelemetry) != 0U,
                                     (mask & kSyncBitBattery) != 0U);
    }
}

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

void pushLinkEvent(LinkEventType type,
                   const NimBLEConnInfo& connInfo,
                   int reason = 0,
                   uint16_t mtuOverride = 0) {
    if (g_linkQueue == nullptr) {
        return;
    }
    LinkEvent evt{};
    evt.type = type;
    evt.handle = connInfo.getConnHandle();
    evt.mtu = (mtuOverride != 0) ? mtuOverride : connInfo.getMTU();
    evt.conn_interval = connInfo.getConnInterval();
    evt.reason = reason;
    std::snprintf(evt.addr, sizeof(evt.addr), "%s", connInfo.getAddress().toString().c_str());
    xQueueSend(g_linkQueue, &evt, 0);
}

class ClusterServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo) override {
        if (pServer != nullptr && pServer->getConnectedCount() > kMaxSubscribedPeers) {
            pServer->disconnect(connInfo.getConnHandle());
            return;
        }
        g_advRestartPending.store(false, std::memory_order_release);
        g_connGeneration.fetch_add(1, std::memory_order_acq_rel);
        pushLinkEvent(LinkEventType::CONNECTED, connInfo);
    }

    void onDisconnect(NimBLEServer* pServer, NimBLEConnInfo& connInfo, int reason) override {
        removePeerFromAllSubs(connInfo.getConnHandle());
        g_connGeneration.fetch_add(1, std::memory_order_acq_rel);
        const uint8_t remainingPeers = (pServer != nullptr) ? pServer->getConnectedCount() : 0;
        if (remainingPeers == 0) {
            g_initialSyncPendingMask.store(0, std::memory_order_release);
            resetLastValidNavRawToIdle();
            if (g_navChar != nullptr) {
                g_navChar->setValue(g_lastValidNavRaw, g_lastValidNavLen);
            }
            if (g_navQueue != nullptr) {
                const NavUpdate idleUpd{nav_proto::NavState{}, true};
                xQueueOverwrite(g_navQueue, &idleUpd);
            }
            g_zeroPeerEpoch.fetch_add(1, std::memory_order_release);
        }
        pushLinkEvent(LinkEventType::DISCONNECTED, connInfo, reason);
        if (remainingPeers == 0) {
            const bool advOk = NimBLEDevice::startAdvertising();
            g_advRestartPending.store(!advOk, std::memory_order_release);
        }
    }

    void onMTUChange(uint16_t MTU, NimBLEConnInfo& connInfo) override {
        pushLinkEvent(LinkEventType::MTU_UPDATED, connInfo, 0, MTU);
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
            if (val.size() <= sizeof(g_lastValidNavRaw)) {
                std::memcpy(g_lastValidNavRaw, val.data(), val.size());
                g_lastValidNavLen = val.size();
            }
            g_rxValidCount.fetch_add(1, std::memory_order_relaxed);
            if (g_navQueue != nullptr) {
                const NavUpdate upd{frame, false};
                xQueueOverwrite(g_navQueue, &upd);
            }
            return;
        }

        // Restore the last valid Nav Frame so subsequent GATT READs never observe malformed bytes.
        pCharacteristic->setValue(g_lastValidNavRaw, g_lastValidNavLen);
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

        if (notifyEnabled) {
            g_initialSyncPendingMask.fetch_or(
                isBattery ? kSyncBitBattery : kSyncBitTelemetry,
                std::memory_order_release);
        }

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

struct NimbleNotifyContext {
    const SubPeerList& telSubs;
    const SubPeerList& battSubs;
    uint32_t connGeneration;
};

bool notifyTelemetryCallback(const telemetry_proto::TelemetryState& state, void* ctx) {
    auto* notifyCtx = static_cast<NimbleNotifyContext*>(ctx);
    if (notifyCtx == nullptr || g_telemetryChar == nullptr || notifyCtx->telSubs.count == 0) {
        return false;
    }
    if (g_connGeneration.load(std::memory_order_acquire) != notifyCtx->connGeneration) {
        return false;
    }

    uint8_t frame[telemetry_proto::kFrameSize]{};
    const size_t len = telemetry_proto::encode(state, frame, sizeof(frame));
    bool anyAccepted = false;
    for (uint8_t i = 0; i < notifyCtx->telSubs.count; ++i) {
        if (g_connGeneration.load(std::memory_order_acquire) != notifyCtx->connGeneration) {
            return false;
        }
        if (g_telemetryChar->notify(frame, len, notifyCtx->telSubs.handles[i])) {
            anyAccepted = true;
            g_txNotifyCount.fetch_add(1, std::memory_order_relaxed);
        }
    }
    return anyAccepted;
}

bool notifyBatteryCallback(uint8_t battPct, void* ctx) {
    auto* notifyCtx = static_cast<NimbleNotifyContext*>(ctx);
    if (notifyCtx == nullptr || g_battLevelChar == nullptr || notifyCtx->battSubs.count == 0) {
        return false;
    }
    if (g_connGeneration.load(std::memory_order_acquire) != notifyCtx->connGeneration) {
        return false;
    }

    const uint8_t clamped = telemetry_proto::clampPercent(battPct);
    bool anyAccepted = false;
    for (uint8_t i = 0; i < notifyCtx->battSubs.count; ++i) {
        if (g_connGeneration.load(std::memory_order_acquire) != notifyCtx->connGeneration) {
            return false;
        }
        if (g_battLevelChar->notify(&clamped, 1, notifyCtx->battSubs.handles[i])) {
            anyAccepted = true;
            g_txNotifyCount.fetch_add(1, std::memory_order_relaxed);
        }
    }
    return anyAccepted;
}

TelemetryNotifyStatus dispatchTelemetry(uint32_t nowMs) {
    TelemetryNotifyStatus status{};
    const uint32_t connGen = g_connGeneration.load(std::memory_order_acquire);
    const uint8_t peers = connectedCount();
    SubPeerList telSubs{};
    SubPeerList battSubs{};
    if (peers > 0) {
        snapshotSubscriptions(telSubs, battSubs);
    }

    NimbleNotifyContext ctx{telSubs, battSubs, connGen};
    const telemetry_sched::NotifyCallbacks callbacks{
        &notifyTelemetryCallback,
        &notifyBatteryCallback,
        &ctx,
    };
    const telemetry_sched::DispatchStatus dStatus =
        g_scheduler.dispatch(nowMs, peers, telSubs.count, battSubs.count, callbacks);
    status.notified_telemetry = dStatus.notified_telemetry;
    status.notified_battery = dStatus.notified_battery;
    status.deferred = dStatus.deferred;
    return status;
}

} // namespace

bool init(const telemetry_proto::TelemetryState& initialTelemetry) {
    g_rxValidCount.store(0, std::memory_order_relaxed);
    g_rxErrorCount.store(0, std::memory_order_relaxed);
    g_txNotifyCount.store(0, std::memory_order_relaxed);
    g_zeroPeerEpoch.store(0, std::memory_order_relaxed);
    g_connGeneration.store(0, std::memory_order_relaxed);
    g_initialSyncPendingMask.store(0, std::memory_order_relaxed);
    g_advRestartPending.store(false, std::memory_order_relaxed);
    g_lastHandledZeroPeerEpoch = 0;
    clearSubscriptions();
    g_scheduler.reset(initialTelemetry);

    bool nimbleStarted = false;

    g_navQueue = xQueueCreate(1, sizeof(NavUpdate));
    g_errQueue = xQueueCreate(1, sizeof(NavErrorEvent));
    g_linkQueue = xQueueCreate(8, sizeof(LinkEvent));
    g_subQueue = xQueueCreate(8, sizeof(SubscribeEvent));
    if (g_navQueue == nullptr || g_errQueue == nullptr ||
        g_linkQueue == nullptr || g_subQueue == nullptr) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }

    if (!NimBLEDevice::init(ble_cfg::kDeviceName)) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }
    nimbleStarted = true;
    NimBLEDevice::setMTU(ble_cfg::kPreferredMtu);

    g_server = NimBLEDevice::createServer();
    if (g_server == nullptr) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }
    g_server->advertiseOnDisconnect(false);
    g_server->setCallbacks(&g_serverCallbacks, false);

    // 1. Custom Cluster Navigation & Telemetry Service
    NimBLEService* pClusterService = g_server->createService(ble_cfg::kClusterServiceUuid);
    if (pClusterService == nullptr) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }

    g_navChar = pClusterService->createCharacteristic(
        ble_cfg::kNavFrameCharUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR,
        nav_proto::kMaxFrameSize);
    if (g_navChar == nullptr) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }

    NimBLEDescriptor* pNavDesc = g_navChar->createDescriptor("2901", NIMBLE_PROPERTY::READ, 32);
    if (pNavDesc != nullptr) {
        pNavDesc->setValue("Nav Frame");
    }

    resetLastValidNavRawToIdle();
    g_navChar->setValue(g_lastValidNavRaw, g_lastValidNavLen);
    g_navChar->setCallbacks(&g_navCharCallbacks);

    g_telemetryChar = pClusterService->createCharacteristic(
        ble_cfg::kTelemetryCharUuid,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY,
        telemetry_proto::kFrameSize);
    if (g_telemetryChar == nullptr) {
        cleanupInitFailure(nimbleStarted);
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
        cleanupInitFailure(nimbleStarted);
        return false;
    }

    g_battLevelChar = pBattService->createCharacteristic(
        NimBLEUUID(ble_cfg::kBatteryLevelCharUuid16),
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY,
        1);
    if (g_battLevelChar == nullptr) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }

    NimBLE2904* pBatt2904 = g_battLevelChar->create2904();
    if (pBatt2904 != nullptr) {
        pBatt2904->setFormat(NimBLE2904::FORMAT_UINT8);
        pBatt2904->setUnit(0x27AD); // percentage
    }
    g_battLevelChar->setCallbacks(&g_telemetryCharCallbacks);

    writeTelemetryAttributes(g_scheduler.current(), true);

    if (!g_server->start()) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }

    NimBLEAdvertising* pAdvertising = NimBLEDevice::getAdvertising();
    if (pAdvertising == nullptr) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }
    // Enable scan response before setName() so the device name moves to scan response
    // while both the 128-bit cluster UUID and 16-bit Battery Service UUID fit in legacy ADV.
    pAdvertising->enableScanResponse(true);
    if (!pAdvertising->addServiceUUID(ble_cfg::kClusterServiceUuid)) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }
    if (!pAdvertising->addServiceUUID(NimBLEUUID(ble_cfg::kBatteryServiceUuid16))) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }
    if (!pAdvertising->setName(ble_cfg::kDeviceName)) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }

    if (!pAdvertising->start()) {
        cleanupInitFailure(nimbleStarted);
        return false;
    }
    return true;
}

bool pollNavUpdate(NavUpdate& out) {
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
    syncZeroPeerEpoch();
    syncInitialSubscribeMask();
    const telemetry_sched::ValueChange change = g_scheduler.setTelemetry(next);
    if (change.value_changed) {
        writeTelemetryAttributes(g_scheduler.current(), change.batt_pct_changed);
    }

    TelemetryNotifyStatus status = dispatchTelemetry(nowMs);
    status.value_changed = change.value_changed;
    return status;
}

TelemetryNotifyStatus tickTelemetry(uint32_t nowMs) {
    if (g_advRestartPending.load(std::memory_order_acquire)) {
        if (connectedCount() > 0 || isAdvertising() || NimBLEDevice::startAdvertising()) {
            g_advRestartPending.store(false, std::memory_order_release);
        }
    }

    syncZeroPeerEpoch();
    syncInitialSubscribeMask();
    if (!g_scheduler.hasPending() && !(connectedCount() == 0 && g_scheduler.hasAttempted())) {
        return TelemetryNotifyStatus{};
    }
    return dispatchTelemetry(nowMs);
}

const telemetry_proto::TelemetryState& currentTelemetry() {
    return g_scheduler.current();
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
    return g_txNotifyCount.load(std::memory_order_relaxed);
}

} // namespace ble_nav
