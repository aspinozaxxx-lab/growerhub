#pragma once

#include <atomic>
#include <cstdint>

namespace Core {

// Poryadok vosstanovleniya. Vse setevye resheniya ostayutsya v odnoi zadache.
class RuntimeHealth {
 public:
  enum class Action { None, Radio, Restart };
  void Progress(uint32_t now, bool installing = false);
  bool Stalled(uint32_t now) const;
  Action Observe(uint32_t now, bool station, bool mqtt, bool busy);
  bool RestartArmed() const { return armed_; }
 private:
  std::atomic<uint32_t> deadline_{0};
  uint32_t stable_since_ = 0;
  uint32_t last_online_ = 0;
  uint32_t last_station_ = 0;
  uint32_t last_radio_ = 0;
  bool stable_ = false;
  bool armed_ = false;
  bool radio_reset_ = false;
  bool had_station_ = false;
};

}
