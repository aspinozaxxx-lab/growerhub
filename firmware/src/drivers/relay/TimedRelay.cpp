#include "drivers/relay/TimedRelay.h"

#if defined(ARDUINO)
#include <driver/gpio.h>
#include <driver/timer.h>
#include <esp_timer.h>
#include <freertos/task.h>
#include <soc/gpio_sig_map.h>
#include <soc/gpio_struct.h>
#include <soc/gpio_reg.h>
#if CONFIG_IDF_TARGET_ESP32
#include <driver/rmt.h>
#include <soc/rmt_reg.h>
#endif
#endif

namespace Drivers {

namespace {
constexpr uint32_t kIrqPeriodUs = 10000;
constexpr uint32_t kIrqMaxAgeUs = 250000;

#if defined(ARDUINO) && CONFIG_IDF_TARGET_ESP32
bool PreparePulse(uint32_t duration_ms, bool inverted);

// Tolko klassicheskii ESP32 imeet REF_TICK. Kanal 0 zanimaet bloki 0..3.
bool ConfigurePulse(uint8_t pin, bool inverted) {
  rmt_config_t cfg = RMT_DEFAULT_CONFIG_TX(static_cast<gpio_num_t>(pin), RMT_CHANNEL_0);
  cfg.flags = RMT_CHANNEL_FLAGS_AWARE_DFS;
  cfg.clk_div = 250;
  cfg.mem_block_num = 4;
  cfg.tx_config.idle_level = inverted ? RMT_IDLE_LEVEL_HIGH : RMT_IDLE_LEVEL_LOW;
  uint32_t hz = 0;
  const bool ok = rmt_config(&cfg) == ESP_OK;
  if (!TimedRelay::HoldOff(pin, inverted) || !ok ||
      rmt_get_counter_clock(RMT_CHANNEL_0, &hz) != ESP_OK || hz != 4000) return false;

  // Samoproverka RMT vnutri chipa: pin ostayotsya na vyklyuchennom GPIO.
  if (GPIO.func_out_sel_cfg[pin].val != SIG_GPIO_OUT_IDX || !PreparePulse(30, inverted)) return false;
  const int64_t start = esp_timer_get_time();
  bool sending = false;
  uint32_t status = 0;
  bool passed = false;
  while (esp_timer_get_time() - start < 100000) {
    if (rmt_get_status(RMT_CHANNEL_0, &status) != ESP_OK) break;
    if (status & RMT_STATE_CH0_M) sending = true;
    else if (sending) {
      passed = esp_timer_get_time() - start >= 25000;
      break;
    }
    vTaskDelay(1);
  }
  return rmt_tx_stop(RMT_CHANNEL_0) == ESP_OK && passed;
}

bool PreparePulse(uint32_t duration_ms, bool inverted) {
  uint32_t status = 0;
  if (rmt_get_status(RMT_CHANNEL_0, &status) != ESP_OK || (status & RMT_STATE_CH0_M)) return false;
  uint32_t words[TimedRelay::kWordCount];
  const auto count = TimedRelay::Encode(duration_ms, inverted, words, TimedRelay::kWordCount);
  if (!count) return false;
  rmt_item32_t items[TimedRelay::kWordCount];
  for (size_t i = 0; i < count; ++i) items[i].val = words[i];
  // Ves impuls i terminator v pamyati periferii do soedineniya s vyvodom.
  return rmt_fill_tx_items(RMT_CHANNEL_0, items, count, 0) == ESP_OK &&
         rmt_tx_start(RMT_CHANNEL_0, true) == ESP_OK &&
         rmt_set_tx_intr_en(RMT_CHANNEL_0, false) == ESP_OK;
}
#endif
}

size_t TimedRelay::Encode(uint32_t duration_ms, bool inverted, uint32_t* words, size_t capacity) {
  if (!words || !duration_ms || duration_ms > kMaxMs) return 0;
  // 4 tika na ms. Dve odinakovye poloviny, do 16 s na slovo.
  uint32_t half = duration_ms * 2;
  const uint32_t level = inverted ? 0u : 0x8000u;
  size_t used = 0;
  while (half) {
    if (used + 1 >= capacity) return 0;
    const uint32_t ticks = half > 32000 ? 32000 : half;
    const uint32_t item = level | ticks;
    words[used++] = item | (item << 16);
    half -= ticks;
  }
  words[used++] = 0;
  return used;
}

bool TimedRelay::HoldOff(uint8_t pin, bool inverted) {
#if defined(ARDUINO)
  if (pin >= 32 || !GPIO_IS_VALID_OUTPUT_GPIO(pin)) return false;
  const auto gpio = static_cast<gpio_num_t>(pin);
  if (gpio_set_level(gpio, inverted) != ESP_OK) return false;
  GPIO.func_out_sel_cfg[pin].val = SIG_GPIO_OUT_IDX;
  gpio_config_t cfg{};
  cfg.pin_bit_mask = 1ULL << pin;
  cfg.mode = GPIO_MODE_INPUT_OUTPUT;
  if (gpio_config(&cfg) != ESP_OK) return false;
  GPIO.func_out_sel_cfg[pin].val = SIG_GPIO_OUT_IDX;
  return true;
#else
  (void)pin;
  (void)inverted;
  return true;
#endif
}

void TimedRelay::Init(uint8_t pin, bool inverted) {
  pin_ = pin;
  inverted_ = inverted;
  if (!HoldOff(pin, inverted)) return;
#if defined(ARDUINO)
#if CONFIG_IDF_TARGET_ESP32
  if (!ConfigurePulse(pin, inverted)) return;
#endif
  timer_config_t cfg{};
  cfg.alarm_en = TIMER_ALARM_EN;
  cfg.counter_en = TIMER_PAUSE;
  cfg.intr_type = TIMER_INTR_LEVEL;
  cfg.counter_dir = TIMER_COUNT_UP;
  cfg.auto_reload = TIMER_AUTORELOAD_EN;
  cfg.divider = 80;
  ready_ = timer_init(TIMER_GROUP_0, TIMER_0, &cfg) == ESP_OK &&
           timer_set_counter_value(TIMER_GROUP_0, TIMER_0, 0) == ESP_OK &&
           timer_set_alarm_value(TIMER_GROUP_0, TIMER_0, kIrqPeriodUs) == ESP_OK &&
           timer_isr_callback_add(TIMER_GROUP_0, TIMER_0, Interrupt, this, ESP_INTR_FLAG_IRAM) == ESP_OK &&
           timer_start(TIMER_GROUP_0, TIMER_0) == ESP_OK;
#else
  irq_seen_ = ready_ = true;
#endif
}

uint32_t TimedRelay::NowUs() const {
#if defined(ARDUINO)
  return static_cast<uint32_t>(esp_timer_get_time());
#else
  return fake_us_;
#endif
}

bool TimedRelay::PinActive() const {
#if defined(ARDUINO)
  return pin_ < 32 && (gpio_get_level(static_cast<gpio_num_t>(pin_)) != int(inverted_));
#else
  return energized_;
#endif
}

bool TimedRelay::Ready() const {
  const uint32_t last = irq_us_;
  return ready_ && !inhibited_ && irq_seen_ && NowUs() - last < kIrqMaxAgeUs;
}

bool TimedRelay::Pulse(uint32_t duration_ms) {
  if (!duration_ms || duration_ms > kMaxMs || state_ != State::Idle || !Ready() || PinActive()) return false;
  const uint32_t begin = NowUs();
#if defined(ARDUINO) && CONFIG_IDF_TARGET_ESP32
  if (!PreparePulse(duration_ms, inverted_)) return false;
#endif
#if defined(ARDUINO)
  portENTER_CRITICAL(&mux_);
#endif
  start_us_ = refresh_us_ = begin;
  elapsed_us_ = 0;
  limit_us_ = duration_ms * 1000u;
  const uint32_t now = NowUs();
  const bool armed = !inhibited_ && now - begin < limit_us_ && now - begin < kStallUs &&
                     now - irq_us_ < kIrqMaxAgeUs;
  if (armed) {
    state_ = State::On;
#if defined(ARDUINO) && CONFIG_IDF_TARGET_ESP32
    GPIO.func_out_sel_cfg[pin_].val = RMT_SIG_OUT0_IDX;
#elif defined(ARDUINO)
    REG_WRITE(inverted_ ? GPIO_OUT_W1TC_REG : GPIO_OUT_W1TS_REG, 1u << pin_);
#else
    energized_ = true;
#endif
  }
#if defined(ARDUINO)
  portEXIT_CRITICAL(&mux_);
#if CONFIG_IDF_TARGET_ESP32
  if (!armed) rmt_tx_stop(RMT_CHANNEL_0);
#endif
#endif
  return armed;
}

// V preryvanii tolko IRAM, registr GPIO i dannye v operativnoi pamyati.
void TimedRelay::Cut(State reason) {
#if defined(ARDUINO)
  REG_WRITE(inverted_ ? GPIO_OUT_W1TS_REG : GPIO_OUT_W1TC_REG, 1u << pin_);
  GPIO.func_out_sel_cfg[pin_].val = SIG_GPIO_OUT_IDX;
#else
  energized_ = false;
#endif
  if (state_ == State::On) {
#if defined(ARDUINO)
    elapsed_us_ = static_cast<uint32_t>(esp_timer_get_time()) - start_us_;
#else
    elapsed_us_ = fake_us_ - start_us_;
#endif
  }
  state_ = reason;
}

void TimedRelay::Check(uint32_t us) {
  if (state_ != State::On) return;
  if (us - refresh_us_ >= kStallUs) Cut(State::Stalled);
  else if (us - start_us_ >= limit_us_) Cut(State::Deadline);
}

#if defined(ARDUINO)
bool TimedRelay::Interrupt(void* arg) {
  auto* relay = static_cast<TimedRelay*>(arg);
  portENTER_CRITICAL_ISR(&relay->mux_);
  relay->irq_us_ = static_cast<uint32_t>(esp_timer_get_time());
  relay->irq_seen_ = true;
  relay->Check(relay->irq_us_);
  portEXIT_CRITICAL_ISR(&relay->mux_);
  return false;
}
#else
void TimedRelay::InterruptForTest(uint32_t us) {
  fake_us_ = irq_us_ = us;
  Check(us);
}
#endif

TimedRelay::State TimedRelay::Refresh(uint32_t now_ms) {
#if defined(ARDUINO)
  (void)now_ms;
  portENTER_CRITICAL(&mux_);
#else
  InterruptForTest(now_ms * 1000u);
#endif
  const uint32_t now = NowUs();
  Check(now);
  if (state_ == State::On && (!ready_ || now - irq_us_ >= kIrqMaxAgeUs)) Cut(State::Fault);
  if (state_ == State::On) refresh_us_ = now;
  const State result = state_;
#if defined(ARDUINO)
  portEXIT_CRITICAL(&mux_);
#endif
  return result;
}

// Ne zavisim ot MQTT, RMT API ili faylovoi sistemy v zavisshei zadache.
void TimedRelay::InhibitForReset() {
#if defined(ARDUINO)
  portENTER_CRITICAL(&mux_);
#endif
  inhibited_ = true;
  if (state_ == State::On) Cut(State::Fault);
#if defined(ARDUINO)
  portEXIT_CRITICAL(&mux_);
#endif
}

TimedRelay::State TimedRelay::Stop() {
#if defined(ARDUINO)
  portENTER_CRITICAL(&mux_);
#endif
  const State reason = state_;
  if (reason != State::Idle) Cut(State::Idle);
#if defined(ARDUINO)
  portEXIT_CRITICAL(&mux_);
#if CONFIG_IDF_TARGET_ESP32
  if (reason != State::Idle && rmt_tx_stop(RMT_CHANNEL_0) != ESP_OK) ready_ = false;
#endif
#endif
  return reason;
}

}
