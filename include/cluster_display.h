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

#if defined(CLUSTER_DISPLAY_HOST_TEST) && CLUSTER_DISPLAY_HOST_TEST
namespace test_hooks {
int canvasWidth();
int canvasHeight();
void setCanvas(uint16_t* canvas);
void drawFilledRect(int x, int y, int w, int h, uint16_t color);
void drawTextLine(int x, int y, const char* text, int scale, uint16_t color, int maxWidthPx);
void drawManeuver(int boxX, int boxY, int boxSize, nav_proto::NavManeuver maneuver, nav_proto::NavStatus status);
void renderFrame(const ViewState& state);
} // namespace test_hooks
#endif

} // namespace cluster_display
