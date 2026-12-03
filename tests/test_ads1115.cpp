#include "ads1115.h"

#include <cassert>
#include <cstdint>
#include <cstdio>

namespace {

struct FakeAdsDevice {
    uint8_t expectedAddr{ads1115::kDefaultAddr};
    uint16_t lastWrittenConfig{0};
    uint16_t ch0Raw{0};
    uint16_t ch1Raw{0};
    bool conversionDone{true};
    bool failNextRead{false};
    int writeCalls{0};

    ads1115::RegisterOps ops() {
        return ads1115::RegisterOps{&writeReg16, &readReg16, this};
    }

    static bool writeReg16(uint8_t addr7, uint8_t reg, uint16_t value, void* ctx) {
        auto* self = static_cast<FakeAdsDevice*>(ctx);
        if (addr7 != self->expectedAddr || reg != ads1115::kRegConfig) {
            return false;
        }
        self->lastWrittenConfig = value;
        ++self->writeCalls;
        return true;
    }

    static bool readReg16(uint8_t addr7, uint8_t reg, uint16_t& outValue, void* ctx) {
        auto* self = static_cast<FakeAdsDevice*>(ctx);
        if (self->failNextRead) {
            self->failNextRead = false;
            return false;
        }
        if (addr7 != self->expectedAddr) {
            return false;
        }
        if (reg == ads1115::kRegConfig) {
            outValue = self->conversionDone ? 0x8000U : 0x0000U;
            return true;
        }
        if (reg == ads1115::kRegConversion) {
            const uint16_t mux = (self->lastWrittenConfig >> 12) & 0x07U;
            outValue = (mux == 0x04U) ? self->ch0Raw : self->ch1Raw;
            return true;
        }
        return false;
    }
};

void testConfigAndRawMath() {
    // CH0..3: OS=1, MUX=4+ch, PGA=001 (+/-4.096V), MODE=1, DR=100 (128 SPS), COMP_QUE=11.
    assert(ads1115::buildSingleShotConfig(0) == 0xC383U);
    assert(ads1115::buildSingleShotConfig(1) == 0xD383U);
    assert(ads1115::buildSingleShotConfig(2) == 0xE383U);
    assert(ads1115::buildSingleShotConfig(3) == 0xF383U);

    assert(ads1115::rawToMillivolts(0, 4, 1) == 0U);
    assert(ads1115::rawToMillivolts(-100, 4, 1) == 0U);
    assert(ads1115::rawToMillivolts(16384, 1, 1) == 2048U);
    assert(ads1115::rawToMillivolts(24576, 4, 1) == 12288U);

    assert(!ads1115::exceedsDeadband(12000, 12014, 15));
    assert(ads1115::exceedsDeadband(12000, 12015, 15));
    assert(ads1115::exceedsDeadband(12015, 12000, 15));
}

void testNonBlockingSamplerAndDeadband() {
    ads1115::SamplerConfig cfg{};
    cfg.deadbandMv = 20U;
    cfg.pollIntervalMs = 200U;
    ads1115::Sampler sampler(cfg);

    FakeAdsDevice dev{};
    // 24576 -> 3072 mV * 4 = 12288 mV; 12000 -> 1500 mV * 2 = 3000 mV.
    dev.ch0Raw = 24576U;
    dev.ch1Raw = 12000U;

    uint16_t battMv = 0;
    uint16_t fuelMv = 0;

    // t=0: triggers CH0 conversion.
    assert(!sampler.poll(0, dev.ops(), battMv, fuelMv));
    assert(dev.writeCalls == 1);
    assert(dev.lastWrittenConfig == 0xC383U);

    // t=5: before kConversionWaitMs (10 ms), does not read yet.
    assert(!sampler.poll(5, dev.ops(), battMv, fuelMv));

    // t=10: if OS bit is still 0, stays waiting without advancing.
    dev.conversionDone = false;
    assert(!sampler.poll(10, dev.ops(), battMv, fuelMv));
    assert(dev.writeCalls == 1);

    // t=12: OS bit 1 -> reads CH0 and starts CH1 conversion.
    dev.conversionDone = true;
    assert(!sampler.poll(12, dev.ops(), battMv, fuelMv));
    assert(dev.writeCalls == 2);
    assert(dev.lastWrittenConfig == 0xD383U);

    // t=22: reads CH1 and commits first sample.
    assert(sampler.poll(22, dev.ops(), battMv, fuelMv));
    assert(sampler.hasValidReading());
    assert(battMv == 12288U);
    assert(fuelMv == 3000U);

    // t=100: within pollIntervalMs (200 ms) -> does not start new cycle.
    assert(!sampler.poll(100, dev.ops(), battMv, fuelMv));
    assert(dev.writeCalls == 2);

    // t=225: starts cycle; tiny 8 mV change (< 20 mV deadband) suppresses output.
    dev.ch0Raw = 24592U; // 12296 mV (+8 mV)
    assert(!sampler.poll(225, dev.ops(), battMv, fuelMv));
    assert(!sampler.poll(235, dev.ops(), battMv, fuelMv));
    assert(!sampler.poll(245, dev.ops(), battMv, fuelMv));
    assert(sampler.lastBattMv() == 12288U);

    // t=450: large change (>= 20 mV) triggers update; transient I2C error resets cleanly.
    dev.ch0Raw = 24000U; // 12000 mV (-288 mV)
    assert(!sampler.poll(450, dev.ops(), battMv, fuelMv));
    dev.failNextRead = true;
    assert(!sampler.poll(460, dev.ops(), battMv, fuelMv)); // Recovers to IDLE.

    assert(!sampler.poll(470, dev.ops(), battMv, fuelMv));
    assert(!sampler.poll(480, dev.ops(), battMv, fuelMv));
    assert(sampler.poll(490, dev.ops(), battMv, fuelMv));
    assert(battMv == 12000U);
    assert(fuelMv == 3000U);
}

} // namespace

int main() {
    testConfigAndRawMath();
    testNonBlockingSamplerAndDeadband();
    std::printf("All ads1115 host tests passed (2/2).\n");
    return 0;
}
