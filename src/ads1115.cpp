#include "ads1115.h"

#include <algorithm>

#if !defined(ADS1115_HOST_TEST) || !ADS1115_HOST_TEST
#include "i2c_bus.h"
#endif

namespace ads1115 {

uint16_t buildSingleShotConfig(uint8_t channel) {
    const uint16_t ch = static_cast<uint16_t>(channel & 0x03U);
    // OS=1 (start), MUX=100+ch (AINx vs GND), PGA=001 (+/-4.096V),
    // MODE=1 (single-shot), DR=100 (128 SPS), COMP_QUE=11 (disabled).
    return static_cast<uint16_t>(0x8000U | ((0x04U + ch) << 12) | (0x01U << 9) | 0x0100U | (0x04U << 5) | 0x0003U);
}

uint16_t rawToMillivolts(int16_t raw, uint16_t scaleNum, uint16_t scaleDen) {
    if (raw <= 0 || scaleDen == 0) {
        return 0U;
    }
    const uint64_t adcMv = (static_cast<uint64_t>(raw) * kDefaultFsrMv + 16384ULL) / 32768ULL;
    const uint64_t scaled = (adcMv * scaleNum + (scaleDen / 2U)) / scaleDen;
    return static_cast<uint16_t>(std::min<uint64_t>(scaled, 65535ULL));
}

bool exceedsDeadband(uint16_t prevMv, uint16_t nextMv, uint16_t deadbandMv) {
    const uint16_t diff = (prevMv >= nextMv) ? (prevMv - nextMv) : (nextMv - prevMv);
    return diff >= deadbandMv;
}

Sampler::Sampler(const SamplerConfig& cfg) : cfg_(cfg) {}

void Sampler::reset() {
    state_ = State::IDLE;
    stateEnteredMs_ = 0;
    lastCycleMs_ = 0;
    hasCycle_ = false;
    hasBatt_ = false;
    hasFuel_ = false;
    stagedBattMv_ = 0;
    committedBattMv_ = 0;
    committedFuelMv_ = 0;
}

bool Sampler::poll(uint32_t nowMs, const RegisterOps& ops, uint16_t& outBattMv, uint16_t& outFuelMv) {
    if (ops.writeReg16 == nullptr || ops.readReg16 == nullptr) {
        return false;
    }

    switch (state_) {
        case State::IDLE: {
            if (hasCycle_ && static_cast<uint32_t>(nowMs - lastCycleMs_) < cfg_.pollIntervalMs) {
                return false;
            }
            if (!ops.writeReg16(cfg_.addr7, kRegConfig, buildSingleShotConfig(cfg_.battChannel), ops.ctx)) {
                return false;
            }
            state_ = State::WAIT_BATT;
            stateEnteredMs_ = nowMs;
            return false;
        }

        case State::WAIT_BATT: {
            if (static_cast<uint32_t>(nowMs - stateEnteredMs_) < kConversionWaitMs) {
                return false;
            }
            uint16_t cfgReg = 0;
            if (!ops.readReg16(cfg_.addr7, kRegConfig, cfgReg, ops.ctx)) {
                state_ = State::IDLE;
                return false;
            }
            if ((cfgReg & 0x8000U) == 0U) {
                return false;
            }
            uint16_t convRaw = 0;
            if (!ops.readReg16(cfg_.addr7, kRegConversion, convRaw, ops.ctx)) {
                state_ = State::IDLE;
                return false;
            }
            stagedBattMv_ = rawToMillivolts(static_cast<int16_t>(convRaw), cfg_.battScaleNum, cfg_.battScaleDen);
            if (!ops.writeReg16(cfg_.addr7, kRegConfig, buildSingleShotConfig(cfg_.fuelChannel), ops.ctx)) {
                state_ = State::IDLE;
                return false;
            }
            state_ = State::WAIT_FUEL;
            stateEnteredMs_ = nowMs;
            return false;
        }

        case State::WAIT_FUEL: {
            if (static_cast<uint32_t>(nowMs - stateEnteredMs_) < kConversionWaitMs) {
                return false;
            }
            uint16_t cfgReg = 0;
            if (!ops.readReg16(cfg_.addr7, kRegConfig, cfgReg, ops.ctx)) {
                state_ = State::IDLE;
                return false;
            }
            if ((cfgReg & 0x8000U) == 0U) {
                return false;
            }
            uint16_t convRaw = 0;
            if (!ops.readReg16(cfg_.addr7, kRegConversion, convRaw, ops.ctx)) {
                state_ = State::IDLE;
                return false;
            }
            const uint16_t fuelMv =
                rawToMillivolts(static_cast<int16_t>(convRaw), cfg_.fuelScaleNum, cfg_.fuelScaleDen);

            state_ = State::IDLE;
            lastCycleMs_ = nowMs;
            hasCycle_ = true;

            const bool firstRead = !hasBatt_ || !hasFuel_;
            const bool battChanged = firstRead || exceedsDeadband(committedBattMv_, stagedBattMv_, cfg_.deadbandMv);
            const bool fuelChanged = firstRead || exceedsDeadband(committedFuelMv_, fuelMv, cfg_.deadbandMv);
            if (!firstRead && !battChanged && !fuelChanged) {
                return false;
            }

            if (battChanged) {
                committedBattMv_ = stagedBattMv_;
                hasBatt_ = true;
            }
            if (fuelChanged) {
                committedFuelMv_ = fuelMv;
                hasFuel_ = true;
            }
            outBattMv = committedBattMv_;
            outFuelMv = committedFuelMv_;
            return true;
        }
    }

    return false;
}

#if !defined(ADS1115_HOST_TEST) || !ADS1115_HOST_TEST
namespace {

bool i2cWriteReg16(uint8_t addr7, uint8_t reg, uint16_t value, void*) {
    const uint8_t payload[3] = {
        reg,
        static_cast<uint8_t>((value >> 8) & 0xFFU),
        static_cast<uint8_t>(value & 0xFFU),
    };
    return i2c_bus::write(addr7, payload, sizeof(payload)) == ESP_OK;
}

bool i2cReadReg16(uint8_t addr7, uint8_t reg, uint16_t& outValue, void*) {
    uint8_t rx[2]{};
    if (i2c_bus::writeRead(addr7, &reg, 1, rx, sizeof(rx)) != ESP_OK) {
        return false;
    }
    outValue = static_cast<uint16_t>((static_cast<uint16_t>(rx[0]) << 8) | rx[1]);
    return true;
}

Sampler g_sampler{};
bool g_present = false;
uint8_t g_addr7 = kDefaultAddr;

} // namespace

bool init(uint8_t addr7) {
    g_present = false;
    g_addr7 = addr7;
    if (!i2c_bus::isInitialized()) {
        return false;
    }
    uint16_t cfg = 0;
    if (!i2cReadReg16(addr7, kRegConfig, cfg, nullptr)) {
        return false;
    }
    SamplerConfig sc{};
    sc.addr7 = addr7;
    g_sampler = Sampler(sc);
    g_sampler.reset();
    g_present = true;
    return true;
}

bool isPresent() {
    return g_present;
}

bool poll(uint32_t nowMs, uint16_t& outBattMv, uint16_t& outFuelMv) {
    if (!g_present) {
        return false;
    }
    const RegisterOps ops{&i2cWriteReg16, &i2cReadReg16, nullptr};
    return g_sampler.poll(nowMs, ops, outBattMv, outFuelMv);
}
#endif

} // namespace ads1115
