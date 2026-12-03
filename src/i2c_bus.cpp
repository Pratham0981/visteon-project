#include "i2c_bus.h"

#include <driver/i2c.h>
#include <freertos/FreeRTOS.h>
#include <freertos/task.h>

namespace i2c_bus {
namespace {

constexpr i2c_port_t kPort = I2C_NUM_0;
bool g_initialized = false;

} // namespace

bool init(int sdaPin, int sclPin, uint32_t clkHz) {
    if (g_initialized) {
        return true;
    }

    i2c_config_t conf{};
    conf.mode = I2C_MODE_MASTER;
    conf.sda_io_num = sdaPin;
    conf.scl_io_num = sclPin;
    conf.sda_pullup_en = GPIO_PULLUP_ENABLE;
    conf.scl_pullup_en = GPIO_PULLUP_ENABLE;
    conf.master.clk_speed = clkHz;

    if (i2c_param_config(kPort, &conf) != ESP_OK) {
        return false;
    }

    const esp_err_t err = i2c_driver_install(kPort, conf.mode, 0, 0, 0);
    if (err != ESP_OK && err != ESP_ERR_INVALID_STATE) {
        return false;
    }

    g_initialized = true;
    return true;
}

bool isInitialized() {
    return g_initialized;
}

esp_err_t write(uint8_t addr7, const uint8_t* data, size_t len, uint32_t timeoutMs) {
    if (!g_initialized || data == nullptr || len == 0) {
        return ESP_ERR_INVALID_STATE;
    }
    return i2c_master_write_to_device(kPort, addr7, data, len, pdMS_TO_TICKS(timeoutMs));
}

esp_err_t writeRead(uint8_t addr7,
                    const uint8_t* tx,
                    size_t txLen,
                    uint8_t* rx,
                    size_t rxLen,
                    uint32_t timeoutMs) {
    if (!g_initialized || tx == nullptr || txLen == 0 || rx == nullptr || rxLen == 0) {
        return ESP_ERR_INVALID_STATE;
    }
    return i2c_master_write_read_device(kPort, addr7, tx, txLen, rx, rxLen, pdMS_TO_TICKS(timeoutMs));
}

} // namespace i2c_bus
