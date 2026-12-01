#pragma once

#include <cstdint>

#include "nav_protocol.h"
#include "telemetry_protocol.h"

namespace cluster_display {

struct ViewState {
    bool ble_ready{false};
    bool ble_connected{false};
    bool advertising{false};
    char device_name[24]{};
    char mac_addr[24]{};
    nav_proto::NavState nav{};
    telemetry_proto::TelemetryState tel{};
    uint32_t rx_ok{0};
    uint32_t tx_ntf{0};
};

bool init();
bool isReady();
void render(const ViewState& state, bool force = false);

} // namespace cluster_display
