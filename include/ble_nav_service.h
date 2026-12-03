#pragma once

#include <cstdint>
#include <type_traits>
#include "nav_protocol.h"
#include "telemetry_protocol.h"

namespace ble_nav {

enum class LinkEventType : uint8_t {
    CONNECTED = 0,
    DISCONNECTED,
    MTU_UPDATED
};

enum class TelemetryCharId : uint8_t {
    CLUSTER_TELEMETRY = 0,
    BATTERY_LEVEL
};

struct LinkEvent {
    LinkEventType type{LinkEventType::CONNECTED};
    uint16_t handle{0};
    uint16_t mtu{23};
    uint16_t conn_interval{0};
    int reason{0};
    char addr[18]{};
};

struct NavErrorEvent {
    nav_proto::DecodeError error{nav_proto::DecodeError::OK};
    uint16_t len{0};
};

struct SubscribeEvent {
    TelemetryCharId target{TelemetryCharId::CLUSTER_TELEMETRY};
    uint16_t handle{0};
    uint16_t sub_value{0}; // 0=off, 1=notify, 2=indicate, 3=both
};

struct NavUpdate {
    nav_proto::NavState state{};
    bool from_disconnect{false};
};

static_assert(std::is_trivially_copyable<LinkEvent>::value,
              "LinkEvent must be trivially copyable for FreeRTOS queues");
static_assert(std::is_trivially_copyable<NavErrorEvent>::value,
              "NavErrorEvent must be trivially copyable for FreeRTOS queues");
static_assert(std::is_trivially_copyable<SubscribeEvent>::value,
              "SubscribeEvent must be trivially copyable for FreeRTOS queues");
static_assert(std::is_trivially_copyable<NavUpdate>::value,
              "NavUpdate must be trivially copyable for FreeRTOS queues");

struct TelemetryNotifyStatus {
    bool value_changed{false};
    bool notified_telemetry{false};
    bool notified_battery{false};
    bool deferred{false};
};

/**
 * @brief Initialize NimBLE GATT Server, Cluster Nav/Telemetry Service,
 *        standard Battery Service (0x180F), and advertising.
 */
bool init(const telemetry_proto::TelemetryState& initialTelemetry = telemetry_proto::TelemetryState{});

/**
 * @brief Pop the latest decoded NavUpdate (with disconnect origin flag).
 */
bool pollNavUpdate(NavUpdate& out);

/**
 * @brief Pop the next queued BLE connection/MTU event for safe Core 1 logging.
 */
bool pollLinkEvent(LinkEvent& out);

/**
 * @brief Pop the latest rejected write diagnostic if an invalid frame arrived.
 */
bool pollNavError(NavErrorEvent& out);

/**
 * @brief Pop the next CCCD subscribe/unsubscribe event for safe Core 1 logging.
 */
bool pollSubscribeEvent(SubscribeEvent& out);

/**
 * @brief Update GATT telemetry values immediately and send rate-limited notifications (<= 1 Hz).
 */
TelemetryNotifyStatus updateTelemetry(const telemetry_proto::TelemetryState& next, uint32_t nowMs);

/**
 * @brief Flush any deferred telemetry notification once the 1 Hz rate-limit window elapses.
 */
TelemetryNotifyStatus tickTelemetry(uint32_t nowMs);

const telemetry_proto::TelemetryState& currentTelemetry();
uint8_t connectedCount();
bool isAdvertising();
uint32_t rxValidCount();
uint32_t rxErrorCount();
uint32_t txNotifyCount();

} // namespace ble_nav
