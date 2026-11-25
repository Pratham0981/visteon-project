#pragma once

#include <cstdint>
#include "nav_protocol.h"

namespace ble_nav {

enum class LinkEventType : uint8_t {
    CONNECTED = 0,
    DISCONNECTED,
    MTU_UPDATED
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

/**
 * @brief Initialize NimBLE GATT Server, Cluster Nav Service, and advertising.
 */
bool init();

/**
 * @brief Pop the latest decoded NavState if a new valid Nav Frame arrived.
 */
bool pollNavUpdate(nav_proto::NavState& out);

/**
 * @brief Pop the next queued BLE connection/MTU event for safe Core 1 logging.
 */
bool pollLinkEvent(LinkEvent& out);

/**
 * @brief Pop the latest rejected write diagnostic if an invalid frame arrived.
 */
bool pollNavError(NavErrorEvent& out);

uint8_t connectedCount();
bool isAdvertising();
uint32_t rxValidCount();
uint32_t rxErrorCount();

} // namespace ble_nav
