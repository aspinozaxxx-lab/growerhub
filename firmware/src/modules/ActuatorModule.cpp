/*
 * Chto v faile: realizaciya modulya upravleniya nasosom i svetom.
 * Rol v arhitekture: modules.
 * Naznachenie: logika i vzaimodeistvie komponenta v sloe modules.
 * Soderzhit: realizacii metodov i vspomogatelnye funkcii.
 */

#include "modules/ActuatorModule.h"

#include <cstdio>
#include <cstring>

#include "config/HardwareProfile.h"
#include "core/Context.h"
#include "core/EventQueue.h"
#include "services/TimeService.h"
#include "services/PumpDiagnostics.h"
#include "util/Logger.h"

#if defined(ARDUINO)
#include <Arduino.h>
#endif

namespace Modules {

void ActuatorModule::Init(Core::Context& ctx) {
  const Config::HardwareProfile& profile = ctx.hardware ? *ctx.hardware : Config::GetHardwareProfile();

  max_runtime_ms_ = profile.pump_max_runtime_ms;
  diagnostics_ = ctx.pump_diagnostics;
  pump_relay_.Init(profile.pins.pump_relay_pin, profile.pins.pump_relay_inverted);
  light_relay_.Init(profile.pins.light_relay_pin, profile.pins.light_relay_inverted);
  event_queue_ = ctx.event_queue;
  time_ = ctx.time;

  ResetManualState();
  Util::Logger::Info("init ActuatorModule");
}

void ActuatorModule::OnEvent(Core::Context& ctx, const Core::Event& event) {
  (void)ctx;
  (void)event;
}

void ActuatorModule::OnTick(Core::Context& ctx, uint32_t now_ms) {
  (void)ctx;

  if (!manual_active_) {
    return;
  }

  if (pump_relay_.Refresh(now_ms) != Drivers::TimedRelay::State::On) {
    StopPumpInternal();
  }
}

bool ActuatorModule::GuardReady() const {
#if defined(ARDUINO)
  if (!diagnostics_) return false;
#endif
  return max_runtime_ms_ && max_runtime_ms_ <= Drivers::TimedRelay::kMaxMs &&
         pump_relay_.Ready() && (!diagnostics_ || diagnostics_->Healthy());
}

bool ActuatorModule::StartPump(uint32_t duration_s, const char* correlation_id) {
  if (manual_active_ || !duration_s || !GuardReady() || !correlation_id || !*correlation_id ||
      std::strlen(correlation_id) >= sizeof(manual_correlation_id_)) {
    return false;
  }

  const uint64_t requested = static_cast<uint64_t>(duration_s) * 1000;
  const uint32_t limit = requested > max_runtime_ms_ ? max_runtime_ms_ : static_cast<uint32_t>(requested);
  if (diagnostics_ && !diagnostics_->Begin(correlation_id, limit, GetEventTimestampMs())) return false;
  if (!pump_relay_.Pulse(limit)) {
    if (diagnostics_) diagnostics_->Finish(Services::PumpDiagnostics::End::Fault);
    return false;
  }
  if (diagnostics_) diagnostics_->Mark(Services::PumpDiagnostics::Stage::Output);
  manual_active_ = true;
  manual_duration_s_ = (limit + 999) / 1000;
  std::strcpy(manual_correlation_id_, correlation_id);

  manual_started_at_[0] = '\0';
  if (time_) {
    Services::TimeFields fields{};
    if (time_->GetTime(&fields)) {
      std::snprintf(manual_started_at_,
                    sizeof(manual_started_at_),
                    "%04u-%02u-%02uT%02u:%02u:%02uZ",
                    static_cast<unsigned int>(fields.year),
                    static_cast<unsigned int>(fields.month),
                    static_cast<unsigned int>(fields.day),
                    static_cast<unsigned int>(fields.hour),
                    static_cast<unsigned int>(fields.minute),
                    static_cast<unsigned int>(fields.second));
    }
  }

  if (event_queue_) {
    Core::Event event{};
    event.type = Core::EventType::kPumpStarted;
    event.value = GetEventTimestampMs();
    event_queue_->Push(event);
  }

  if (!pump_relay_.Running()) {
    StopPumpInternal();
    return false;
  }
  return true;
}

void ActuatorModule::StopPump(const char* correlation_id) {
  (void)correlation_id;
  StopPumpInternal();
}

bool ActuatorModule::IsPumpRunning() const {
  return manual_active_ && pump_relay_.Running();
}

bool ActuatorModule::IsLightOn() const {
  return light_relay_.Get();
}

void ActuatorModule::SetLight(bool on) {
  light_relay_.Set(on);
}

ManualWateringState ActuatorModule::GetManualWateringState() const {
  ManualWateringState state{};
  state.active = IsPumpRunning();
  state.duration_s = manual_duration_s_;
  state.started_at = manual_started_at_;
  state.correlation_id = manual_correlation_id_;
  return state;
}

void ActuatorModule::ResetManualState() {
  manual_active_ = false;
  manual_duration_s_ = 0;
  manual_correlation_id_[0] = '\0';
  manual_started_at_[0] = '\0';
}

void ActuatorModule::StopPumpInternal() {
  using State = Drivers::TimedRelay::State;
  using End = Services::PumpDiagnostics::End;
  const State reason = pump_relay_.Stop();
  const bool was_running = manual_active_;
  ResetManualState();
  if (was_running && diagnostics_) {
    diagnostics_->Finish(reason == State::Deadline ? End::Deadline :
                         reason == State::Stalled ? End::Stalled :
                         reason == State::On ? End::Stopped : End::Fault, pump_relay_.CutAfterMs());
  }

  if (was_running && event_queue_) {
    Core::Event event{};
    event.type = Core::EventType::kPumpStopped;
    event.value = GetEventTimestampMs();
    event_queue_->Push(event);
  }
}

uint64_t ActuatorModule::GetEventTimestampMs() const {
  if (!time_) {
    return 0;
  }
  uint64_t unix_ms = 0;
  if (!time_->TryGetUnixTimeMs(&unix_ms)) {
    return 0;
  }
  return unix_ms;
}

}
