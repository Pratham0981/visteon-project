#include "telemetry_scheduler.h"

namespace telemetry_sched {

TelemetryScheduler::TelemetryScheduler(uint32_t minNotifyIntervalMs)
    : minNotifyIntervalMs_(minNotifyIntervalMs) {
    reset(telemetry_proto::TelemetryState{});
}

telemetry_proto::TelemetryState TelemetryScheduler::normalize(
    const telemetry_proto::TelemetryState& state) {
    telemetry_proto::TelemetryState normalized = state;
    const bool simulated = (normalized.flags & telemetry_proto::kFlagSimulated) != 0U;
    telemetry_proto::recomputeFlags(normalized, simulated);
    return normalized;
}

void TelemetryScheduler::reset(const telemetry_proto::TelemetryState& initialTelemetry) {
    current_ = normalize(initialTelemetry);
    lastAcceptedTel_ = current_;
    lastAcceptedBattPct_ = current_.batt_pct;
    lastTelAttemptMs_ = 0;
    lastBattAttemptMs_ = 0;
    hasTelAttempted_ = false;
    hasBattAttempted_ = false;
    forceTelPending_ = false;
    forceBattPending_ = false;
}

ValueChange TelemetryScheduler::setTelemetry(const telemetry_proto::TelemetryState& next) {
    const telemetry_proto::TelemetryState normalized = normalize(next);
    ValueChange change{};
    if (normalized != current_) {
        change.value_changed = true;
        change.batt_pct_changed = (normalized.batt_pct != current_.batt_pct);
        current_ = normalized;
    }
    return change;
}

bool TelemetryScheduler::hasDeliverablePending(uint8_t telemetrySubCount,
                                               uint8_t batterySubCount) const {
    return (hasPendingTelemetry() && telemetrySubCount > 0) ||
           (hasPendingBattery() && batterySubCount > 0);
}

void TelemetryScheduler::onAllPeersDisconnected() {
    lastTelAttemptMs_ = 0;
    lastBattAttemptMs_ = 0;
    hasTelAttempted_ = false;
    hasBattAttempted_ = false;
    forceTelPending_ = false;
    forceBattPending_ = false;
}

void TelemetryScheduler::onPeerSubscribed(bool telemetry, bool battery) {
    if (telemetry) {
        forceTelPending_ = true;
    }
    if (battery) {
        forceBattPending_ = true;
    }
}

DispatchStatus TelemetryScheduler::dispatch(uint32_t nowMs,
                                            uint8_t connectedCount,
                                            uint8_t telemetrySubCount,
                                            uint8_t batterySubCount,
                                            const NotifyCallbacks& callbacks) {
    DispatchStatus status{};
    if (connectedCount == 0) {
        onAllPeersDisconnected();
        return status;
    }

    if (hasTelAttempted_ &&
        static_cast<uint32_t>(nowMs - lastTelAttemptMs_) >= minNotifyIntervalMs_) {
        hasTelAttempted_ = false;
    }
    if (hasBattAttempted_ &&
        static_cast<uint32_t>(nowMs - lastBattAttemptMs_) >= minNotifyIntervalMs_) {
        hasBattAttempted_ = false;
    }

    if (!hasPending()) {
        return status;
    }

    const bool wantTel = hasPendingTelemetry() && (telemetrySubCount > 0) &&
                         (callbacks.send_telemetry != nullptr);
    const bool wantBatt = hasPendingBattery() && (batterySubCount > 0) &&
                          (callbacks.send_battery != nullptr);
    if (!wantTel && !wantBatt) {
        return status;
    }

    if (wantTel && !hasTelAttempted_) {
        hasTelAttempted_ = true;
        lastTelAttemptMs_ = nowMs;
        if (callbacks.send_telemetry(current_, callbacks.ctx)) {
            lastAcceptedTel_ = current_;
            forceTelPending_ = false;
            status.notified_telemetry = true;
        }
    }

    if (wantBatt && !hasBattAttempted_) {
        hasBattAttempted_ = true;
        lastBattAttemptMs_ = nowMs;
        if (callbacks.send_battery(current_.batt_pct, callbacks.ctx)) {
            lastAcceptedBattPct_ = current_.batt_pct;
            forceBattPending_ = false;
            status.notified_battery = true;
        }
    }

    const bool telStillPending = hasPendingTelemetry() && (telemetrySubCount > 0) &&
                                 (callbacks.send_telemetry != nullptr);
    const bool battStillPending = hasPendingBattery() && (batterySubCount > 0) &&
                                  (callbacks.send_battery != nullptr);
    status.deferred = telStillPending || battStillPending;

    return status;
}

} // namespace telemetry_sched
