#pragma once

#include <cstddef>
#include <cstdint>
#include <esp_err.h>

namespace i2c_bus {

constexpr int kDefaultSdaPin = 8;
constexpr int kDefaultSclPin = 9;
constexpr uint32_t kDefaultClkHz = 400000U;

/**
 * @brief Initialize legacy driver/i2c.h master bus on I2C_NUM_0.
 *
 * Shared by CH422G IO expander (via ESP_PANEL_BOARD_EXPANDER_SKIP_INIT_HOST=1)
 * and external I2C peripherals such as the 7Semi ADS1115 ADC.
 * Must be called once before cluster_display::init().
 */
bool init(int sdaPin = kDefaultSdaPin,
          int sclPin = kDefaultSclPin,
          uint32_t clkHz = kDefaultClkHz);

bool isInitialized();

esp_err_t write(uint8_t addr7, const uint8_t* data, size_t len, uint32_t timeoutMs = 20);

esp_err_t writeRead(uint8_t addr7,
                    const uint8_t* tx,
                    size_t txLen,
                    uint8_t* rx,
                    size_t rxLen,
                    uint32_t timeoutMs = 20);

} // namespace i2c_bus
