#pragma once

#include <cstdint>

namespace ads1115 {

constexpr uint8_t kDefaultAddr = 0x48;
constexpr uint8_t kRegConversion = 0x00;
constexpr uint8_t kRegConfig = 0x01;
constexpr uint16_t kDefaultFsrMv = 4096U;
constexpr uint32_t kConversionWaitMs = 10U;
constexpr uint32_t kDefaultPollIntervalMs = 200U;
constexpr uint16_t kDefaultDeadbandMv = 15U;

struct RegisterOps {
    bool (*writeReg16)(uint8_t addr7, uint8_t reg, uint16_t value, void* ctx){nullptr};
    bool (*readReg16)(uint8_t addr7, uint8_t reg, uint16_t& outValue, void* ctx){nullptr};
    void* ctx{nullptr};
};

struct SamplerConfig {
    uint8_t addr7{kDefaultAddr};
    uint8_t battChannel{0};
    uint8_t fuelChannel{1};
    uint16_t battScaleNum{4};   // Voltage divider scaling (e.g., 4x for 12V -> ~3.1V)
    uint16_t battScaleDen{1};
    uint16_t fuelScaleNum{2};   // Voltage divider scaling (e.g., 2x for 5V -> ~2.5V)
    uint16_t fuelScaleDen{1};
    uint16_t deadbandMv{kDefaultDeadbandMv};
    uint32_t pollIntervalMs{kDefaultPollIntervalMs};
};

uint16_t buildSingleShotConfig(uint8_t channel);
uint16_t rawToMillivolts(int16_t raw, uint16_t scaleNum = 1, uint16_t scaleDen = 1);
bool exceedsDeadband(uint16_t prevMv, uint16_t nextMv, uint16_t deadbandMv);

/**
 * @brief Non-blocking single-shot ADS1115 two-channel sampler (AIN0=batt, AIN1=fuel).
 */
class Sampler {
public:
    explicit Sampler(const SamplerConfig& cfg = SamplerConfig{});

    void reset();
    bool poll(uint32_t nowMs, const RegisterOps& ops, uint16_t& outBattMv, uint16_t& outFuelMv);

    bool hasValidReading() const { return hasBatt_ && hasFuel_; }
    uint16_t lastBattMv() const { return committedBattMv_; }
    uint16_t lastFuelMv() const { return committedFuelMv_; }

private:
    enum class State : uint8_t {
        IDLE = 0,
        WAIT_BATT,
        WAIT_FUEL
    };

    SamplerConfig cfg_{};
    State state_{State::IDLE};
    uint32_t stateEnteredMs_{0};
    uint32_t lastCycleMs_{0};
    bool hasCycle_{false};
    bool hasBatt_{false};
    bool hasFuel_{false};
    uint16_t stagedBattMv_{0};
    uint16_t committedBattMv_{0};
    uint16_t committedFuelMv_{0};
};

#if !defined(ADS1115_HOST_TEST) || !ADS1115_HOST_TEST
bool init(uint8_t addr7 = kDefaultAddr);
bool isPresent();
bool poll(uint32_t nowMs, uint16_t& outBattMv, uint16_t& outFuelMv);
#endif

} // namespace ads1115
