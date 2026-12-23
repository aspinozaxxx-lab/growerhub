#pragma once

#include <cstddef>
#include <cstdint>

#if defined(ARDUINO)
#include <esp_attr.h>
#include <freertos/FreeRTOS.h>
#endif

namespace Drivers {

// Odnokratnyi impuls. Prodlenie aktivnogo impulsa cherez Pulse zapreshcheno.
class TimedRelay {
 public:
  enum class State : uint8_t { Idle, On, Deadline, Stalled, Fault };
  static constexpr uint32_t kMaxMs = 3600000;
  static constexpr uint32_t kStallUs = 10000000;
  static constexpr size_t kWordCount = 256;
  static bool HoldOff(uint8_t pin, bool inverted);
  void Init(uint8_t pin, bool inverted);
  bool Pulse(uint32_t duration_ms);
  State Refresh(uint32_t now_ms);
  State Stop();
  void InhibitForReset();
  uint32_t CutAfterMs() const { return elapsed_us_ / 1000u; }
  bool Running() const { return state_ == State::On; }
  bool PinActive() const;
  bool Ready() const;

#if defined(UNIT_TEST)
  void InterruptForTest(uint32_t us);
  void FailForTest() { ready_ = false; }
  bool EnergizedForTest() const { return energized_; }
#endif
  // Poluslova RMT, poslednee slovo obyazatelno nulevoe.
  static size_t Encode(uint32_t duration_ms, bool inverted, uint32_t* words, size_t capacity);

 private:
#if defined(ARDUINO)
  static bool IRAM_ATTR Interrupt(void* arg);
  void IRAM_ATTR Check(uint32_t us);
  void IRAM_ATTR Cut(State reason);
  portMUX_TYPE mux_ = portMUX_INITIALIZER_UNLOCKED;
#else
  void Check(uint32_t us);
  void Cut(State reason);
  uint32_t fake_us_ = 0;
  bool energized_ = false;
#endif
  uint32_t NowUs() const;
  bool ready_ = false;
  uint8_t pin_ = 0;
  bool inverted_ = false;
  volatile bool irq_seen_ = false;
  volatile uint32_t irq_us_ = 0;
  volatile State state_ = State::Idle;
  volatile bool inhibited_ = false;
  uint32_t start_us_ = 0;
  volatile uint32_t elapsed_us_ = 0;
  uint32_t limit_us_ = 0;
  uint32_t refresh_us_ = 0;
};

}
