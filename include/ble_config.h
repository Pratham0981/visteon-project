#pragma once

#include <cstdint>

namespace ble_cfg {
constexpr const char* kDeviceName = "Cluster-BLE";
constexpr uint16_t kPreferredMtu = 256;
constexpr uint32_t kHeartbeatIntervalMs = 5000;
} // namespace ble_cfg
