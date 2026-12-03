#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

CXX="${CXX:-g++}"
CXXFLAGS=(-std=gnu++17 -Wall -Wextra -Werror -Iinclude)

BUILD_DIR="$(mktemp -d "${PWD}/.host_test_bin.XXXXXX")"
trap 'rm -rf "$BUILD_DIR"' EXIT

"$CXX" "${CXXFLAGS[@]}" src/telemetry_protocol.cpp src/telemetry_scheduler.cpp tests/test_telemetry_scheduler.cpp -o "$BUILD_DIR/test_telemetry_scheduler"
"$BUILD_DIR/test_telemetry_scheduler"

"$CXX" "${CXXFLAGS[@]}" src/telemetry_protocol.cpp tests/test_telemetry_protocol.cpp -o "$BUILD_DIR/test_telemetry_protocol"
"$BUILD_DIR/test_telemetry_protocol"

"$CXX" "${CXXFLAGS[@]}" src/nav_protocol.cpp tests/test_nav_protocol.cpp -o "$BUILD_DIR/test_nav_protocol"
"$BUILD_DIR/test_nav_protocol"

"$CXX" "${CXXFLAGS[@]}" -DCLUSTER_DISPLAY_HOST_TEST=1 src/nav_protocol.cpp src/cluster_display.cpp tests/test_cluster_display.cpp -o "$BUILD_DIR/test_cluster_display"
"$BUILD_DIR/test_cluster_display"

"$CXX" "${CXXFLAGS[@]}" -DADS1115_HOST_TEST=1 src/ads1115.cpp tests/test_ads1115.cpp -o "$BUILD_DIR/test_ads1115"
"$BUILD_DIR/test_ads1115"
