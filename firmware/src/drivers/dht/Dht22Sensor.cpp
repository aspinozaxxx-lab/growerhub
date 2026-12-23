/*
 * Chto v faile: realizaciya drivera datchika DHT22.
 * Rol v arhitekture: drivers.
 * Naznachenie: logika i vzaimodeistvie komponenta v sloe drivers.
 * Soderzhit: realizacii metodov i vspomogatelnye funkcii.
 */

#include "drivers/dht/Dht22Sensor.h"

#include <cmath>

#if defined(ARDUINO)
#include <Arduino.h>
#include <driver/gpio.h>
#include <esp_timer.h>
#endif

namespace Drivers {
namespace {
using Error = Dht22Sensor::ReadError;

// Ozhidanie po chasam, a ne po chislu ciklov CPU. Preryvaniya vsegda razresheny.
template <typename Clock, typename Level>
Error Capture(Clock micros_now, Level high, float& temperature, float& humidity) {
  const uint32_t start = micros_now();
  uint32_t edge = start;
  auto pulse = [&](bool level, uint32_t& width) {
    uint32_t now;
    do {
      now = micros_now();
      if (now - start >= 6000u || now - edge >= 150u) return false;
    } while (high() == level);
    width = now - edge;
    edge = now;
    return true;
  };
  uint32_t low = 0, hi = 0;
  if (!pulse(true, hi)) return Error::kNoResponse;
  if (!pulse(false, low) || !pulse(true, hi)) return Error::kTimeout;
  if (low < 35 || hi < 35 || low > 130 || hi > 130) return Error::kInvalidFrame;
  uint8_t bytes[5]{};
  for (unsigned bit = 0; bit < 40; ++bit) {
    if (!pulse(false, low) || !pulse(true, hi)) return Error::kTimeout;
    if (low < 22 || low > 90 || hi < 9 || hi > 105) return Error::kInvalidFrame;
    bytes[bit / 8] = (bytes[bit / 8] << 1) | (hi >= 48);
  }
  if (uint8_t(bytes[0] + bytes[1] + bytes[2] + bytes[3]) != bytes[4]) return Error::kChecksum;
  const int rh = (int(bytes[0]) << 8) | bytes[1];
  const int t = ((int(bytes[2] & 0x7f) << 8) | bytes[3]) * ((bytes[2] & 0x80) ? -1 : 1);
  if (rh > 1000 || t < -400 || t > 800) return Error::kInvalidFrame;
  humidity = rh / 10.0f;
  temperature = t / 10.0f;
  return Error::kNone;
}
}

void Dht22Sensor::Init(uint8_t pin) {
  pin_ = pin;
  available_ = false;
  last_temp_c_ = 0.0f;
  last_humidity_ = 0.0f;
  last_attempt_ms_ = 0;
  has_read_ = false;
  last_error_ = ReadError::kNone;
#if defined(ARDUINO)
  const auto gpio = static_cast<gpio_num_t>(pin_);
  gpio_config_t cfg{};
  cfg.pin_bit_mask = 1ULL << pin_;
  cfg.mode = GPIO_MODE_INPUT_OUTPUT_OD;
  cfg.pull_up_en = GPIO_PULLUP_ENABLE;
  initialized_ = gpio_set_level(gpio, 1) == ESP_OK && gpio_config(&cfg) == ESP_OK;
#endif
}

bool Dht22Sensor::Read(uint32_t now_ms, float* out_temp_c, float* out_humidity) {
  if (!out_temp_c || !out_humidity) {
    return false;
  }
  if (has_read_ && now_ms - last_attempt_ms_ < kMinReadIntervalMs) {
    *out_temp_c = last_temp_c_;
    *out_humidity = last_humidity_;
    return available_;
  }

  last_attempt_ms_ = now_ms;
  has_read_ = true;
  last_error_ = ReadError::kNone;

  float temperature = 0.0f;
  float humidity = 0.0f;
#if defined(UNIT_TEST)
  if (!read_hook_) {
    available_ = false;
    last_error_ = forced_error_ != ReadError::kNone ? forced_error_ : ReadError::kReadFailed;
    return false;
  }
  if (!read_hook_(&temperature, &humidity)) {
    available_ = false;
    last_error_ = forced_error_ != ReadError::kNone ? forced_error_ : ReadError::kReadFailed;
    return false;
  }
#else
  const auto gpio = static_cast<gpio_num_t>(pin_);
  if (!initialized_ || gpio_set_level(gpio, 0) != ESP_OK) {
    available_ = false;
    last_error_ = ReadError::kReadFailed;
    return false;
  }
  delayMicroseconds(1200);
  if (gpio_set_level(gpio, 1) != ESP_OK) {
    available_ = false;
    last_error_ = ReadError::kReadFailed;
    return false;
  }
  last_error_ = Capture([] { return uint32_t(esp_timer_get_time()); },
                        [gpio] { return gpio_get_level(gpio) != 0; }, temperature, humidity);
  if (last_error_ != ReadError::kNone) {
    available_ = false;
    return false;
  }
#endif

  if (std::isnan(humidity) || std::isnan(temperature)) {
    available_ = false;
    last_error_ = ReadError::kInvalidFrame;
    return false;
  }

  last_temp_c_ = temperature;
  last_humidity_ = humidity;
  available_ = true;
  last_error_ = ReadError::kNone;
  *out_temp_c = last_temp_c_;
  *out_humidity = last_humidity_;
  return true;
}

bool Dht22Sensor::IsAvailable() const {
  return available_;
}

float Dht22Sensor::GetLastTemperature() const {
  return last_temp_c_;
}

float Dht22Sensor::GetLastHumidity() const {
  return last_humidity_;
}

Dht22Sensor::ReadError Dht22Sensor::GetLastError() const {
  return last_error_;
}

const char* Dht22Sensor::GetLastErrorCode() const {
  switch (last_error_) {
    case ReadError::kNoResponse:
      return "no_response";
    case ReadError::kTimeout:
      return "timeout";
    case ReadError::kChecksum:
      return "checksum";
    case ReadError::kInvalidFrame:
      return "invalid_frame";
    case ReadError::kReadFailed:
      return "read_failed";
    case ReadError::kNone:
    default:
      return "none";
  }
}

uint8_t Dht22Sensor::GetPin() const {
  return pin_;
}

#if defined(UNIT_TEST)
Dht22Sensor::ReadError Dht22Sensor::SimulateFrame(const uint16_t (&widths)[83], bool stuck_high,
                                                  uint32_t start, float& temperature, float& humidity,
                                                  uint32_t& elapsed) {
  elapsed = 0;
  unsigned i = 0;
  uint32_t end = widths[0];
  return Capture([&] { return start + elapsed++; }, [&] {
    while (i < 83 && elapsed >= end) {
      if (++i < 83) end += widths[i];
    }
    return i == 83 ? stuck_high : (i % 2 == 0);
  }, temperature, humidity);
}

void Dht22Sensor::SetReadHook(ReadHook hook) {
  read_hook_ = hook;
}

void Dht22Sensor::SetForcedErrorForTests(ReadError error) {
  forced_error_ = error;
}
#endif

}
