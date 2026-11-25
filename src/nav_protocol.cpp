#include "nav_protocol.h"

#include <cstring>

namespace nav_proto {

DecodeError decode(const uint8_t* data, size_t len, NavState& out) {
    if (data == nullptr) {
        return DecodeError::NULL_BUFFER;
    }
    if (len < kHeaderSize || len > kMaxFrameSize) {
        return DecodeError::INVALID_LENGTH;
    }
    if (data[0] != kProtocolVersion) {
        return DecodeError::UNSUPPORTED_VERSION;
    }
    if (data[2] > static_cast<uint8_t>(NavStatus::ARRIVED)) {
        return DecodeError::INVALID_STATUS;
    }
    if (data[3] > static_cast<uint8_t>(NavManeuver::ARRIVE)) {
        return DecodeError::INVALID_MANEUVER;
    }

    const uint8_t streetLen = data[13];
    if (streetLen > kMaxStreetLen || (kHeaderSize + static_cast<size_t>(streetLen)) != len) {
        return DecodeError::STREET_LENGTH_MISMATCH;
    }

    out.version = data[0];
    out.seq = data[1];
    out.status = static_cast<NavStatus>(data[2]);
    out.maneuver = static_cast<NavManeuver>(data[3]);
    out.roundabout_exit = data[4];
    out.dist_to_turn_m = static_cast<uint32_t>(data[5]) |
                         (static_cast<uint32_t>(data[6]) << 8) |
                         (static_cast<uint32_t>(data[7]) << 16) |
                         (static_cast<uint32_t>(data[8]) << 24);
    out.eta_min = static_cast<uint16_t>(data[9]) |
                  (static_cast<uint16_t>(data[10]) << 8);
    out.rem_dist_100m = static_cast<uint16_t>(data[11]) |
                        (static_cast<uint16_t>(data[12]) << 8);
    out.street_len = streetLen;

    for (uint8_t i = 0; i < streetLen; ++i) {
        const uint8_t c = data[kHeaderSize + i];
        // Sanitize ASCII control bytes while keeping printable ASCII and UTF-8 multibyte sequences intact.
        out.street[i] = (c < 0x20 || c == 0x7F) ? ' ' : static_cast<char>(c);
    }
    out.street[streetLen] = '\0';
    return DecodeError::OK;
}

size_t encodeIdleFrame(uint8_t* buf, size_t bufLen) {
    if (buf == nullptr || bufLen < kHeaderSize) {
        return 0;
    }
    std::memset(buf, 0, kHeaderSize);
    buf[0] = kProtocolVersion;
    return kHeaderSize;
}

const char* statusName(NavStatus status) {
    switch (status) {
        case NavStatus::IDLE:       return "IDLE";
        case NavStatus::NAVIGATING: return "NAVIGATING";
        case NavStatus::REROUTING:  return "REROUTING";
        case NavStatus::ARRIVED:    return "ARRIVED";
        default:                    return "UNKNOWN";
    }
}

const char* maneuverName(NavManeuver maneuver) {
    switch (maneuver) {
        case NavManeuver::NONE:         return "NONE";
        case NavManeuver::STRAIGHT:     return "STRAIGHT";
        case NavManeuver::SLIGHT_LEFT:  return "SLIGHT_LEFT";
        case NavManeuver::LEFT:         return "LEFT";
        case NavManeuver::SHARP_LEFT:   return "SHARP_LEFT";
        case NavManeuver::SLIGHT_RIGHT: return "SLIGHT_RIGHT";
        case NavManeuver::RIGHT:        return "RIGHT";
        case NavManeuver::SHARP_RIGHT:  return "SHARP_RIGHT";
        case NavManeuver::UTURN_LEFT:   return "UTURN_LEFT";
        case NavManeuver::UTURN_RIGHT:  return "UTURN_RIGHT";
        case NavManeuver::ROUNDABOUT:   return "ROUNDABOUT";
        case NavManeuver::MERGE:        return "MERGE";
        case NavManeuver::KEEP_LEFT:    return "KEEP_LEFT";
        case NavManeuver::KEEP_RIGHT:   return "KEEP_RIGHT";
        case NavManeuver::EXIT_LEFT:    return "EXIT_LEFT";
        case NavManeuver::EXIT_RIGHT:   return "EXIT_RIGHT";
        case NavManeuver::ARRIVE:       return "ARRIVE";
        default:                        return "UNKNOWN";
    }
}

const char* errorName(DecodeError err) {
    switch (err) {
        case DecodeError::OK:                     return "OK";
        case DecodeError::NULL_BUFFER:            return "NULL_BUFFER";
        case DecodeError::INVALID_LENGTH:         return "INVALID_LENGTH";
        case DecodeError::UNSUPPORTED_VERSION:    return "UNSUPPORTED_VERSION";
        case DecodeError::INVALID_STATUS:         return "INVALID_STATUS";
        case DecodeError::INVALID_MANEUVER:       return "INVALID_MANEUVER";
        case DecodeError::STREET_LENGTH_MISMATCH: return "STREET_LENGTH_MISMATCH";
        default:                                  return "UNKNOWN";
    }
}

} // namespace nav_proto
