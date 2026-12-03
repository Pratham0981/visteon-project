#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

CXX="${CXX:-g++}"
CXXFLAGS=(-std=gnu++17 -Wall -Wextra -Werror -Iinclude)

"$CXX" "${CXXFLAGS[@]}" src/telemetry_protocol.cpp src/telemetry_scheduler.cpp tests/test_telemetry_scheduler.cpp -o /tmp/test_telemetry_scheduler
/tmp/test_telemetry_scheduler

"$CXX" "${CXXFLAGS[@]}" src/telemetry_protocol.cpp tests/test_telemetry_protocol.cpp -o /tmp/test_telemetry_protocol
/tmp/test_telemetry_protocol

"$CXX" "${CXXFLAGS[@]}" src/nav_protocol.cpp tests/test_nav_protocol.cpp -o /tmp/test_nav_protocol
/tmp/test_nav_protocol

"$CXX" "${CXXFLAGS[@]}" -DCLUSTER_DISPLAY_HOST_TEST=1 src/nav_protocol.cpp src/cluster_display.cpp tests/test_cluster_display.cpp -o /tmp/test_cluster_display
/tmp/test_cluster_display

"$CXX" "${CXXFLAGS[@]}" -DADS1115_HOST_TEST=1 src/ads1115.cpp tests/test_ads1115.cpp -o /tmp/test_ads1115
/tmp/test_ads1115
