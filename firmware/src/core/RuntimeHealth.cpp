#include "core/RuntimeHealth.h"

namespace Core {
void RuntimeHealth::Progress(uint32_t now, bool installing) {
  deadline_.store(now + (installing ? 180000u : 45000u));
}

bool RuntimeHealth::Stalled(uint32_t now) const {
  return static_cast<int32_t>(now - deadline_.load()) >= 0;
}

RuntimeHealth::Action RuntimeHealth::Observe(uint32_t now, bool station, bool mqtt, bool busy) {
  if (station) {
    had_station_ = true;
    last_station_ = now;
    radio_reset_ = false;
  }
  if (station && mqtt) {
    last_online_ = now;
    if (!stable_) stable_since_ = now;
    stable_ = true;
    if (now - stable_since_ >= 120000u) armed_ = true;
    return Action::None;
  }
  stable_ = false;
  if (busy) return Action::None;
  // Ne perezagruzhat platu po krugu pri nedostupnom routere ili brokere.
  if (armed_ && now - last_online_ >= 300000u) {
    armed_ = false;
    return Action::Restart;
  }
  if (had_station_ && !station && now - last_station_ >= 90000u &&
      (!radio_reset_ || now - last_radio_ >= 600000u)) {
    radio_reset_ = true;
    last_radio_ = now;
    return Action::Radio;
  }
  return Action::None;
}
}
