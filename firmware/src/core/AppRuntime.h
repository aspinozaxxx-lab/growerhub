/*
 * Chto v faile: obyavleniya orkestratora init i tick dlya servisov i moduley.
 * Rol v arhitekture: core.
 * Naznachenie: publichnyi API i tipy dlya sloya core.
 * Soderzhit: klassy, struktury i publichnye metody.
 */

#pragma once

#include <array>
#include <cstddef>

#include "core/Context.h"
#include "core/EventQueue.h"
#include "core/Module.h"
#include "core/Scheduler.h"
#include "core/RuntimeHealth.h"
#include "modules/ActuatorModule.h"
#include "modules/CommandRouterModule.h"
#include "modules/OtaModule.h"
#include "modules/SensorHubModule.h"
#include "modules/StateModule.h"
#include "services/DeviceIdentity.h"
#include "services/MqttService.h"
#include "services/PumpDiagnostics.h"
#include "services/StorageService.h"
#include "services/TimeService.h"
#include "services/WebConfigService.h"
#include "services/WiFiService.h"

namespace Core {

class AppRuntime {
 public:
  /**
   * Init runtime i svyazyvaet servisy/moduli v kontekste.
   */
  void Init();
  /**
   * Odin tick glavnogo cikla obrabotki.
   */
  void Tick();

 private:
  RuntimeHealth health_;
  uint32_t last_health_ms_ = 0;
#if defined(ARDUINO)
  static void Supervise(void* arg);
  void RestartSafely(bool stalled);
#endif
  Scheduler scheduler_;
  EventQueue event_queue_;
  Context context_;

  Services::StorageService storage_service_;
  Services::PumpDiagnostics pump_diagnostics_;
  Services::TimeService time_service_;
  Services::WiFiService wifi_service_;
  Services::WebConfigService web_config_service_;
  Services::MqttService mqtt_service_;
  Services::DeviceIdentity device_identity_;

  Modules::CommandRouterModule command_router_module_;
  Modules::SensorHubModule sensor_hub_module_;
  Modules::ActuatorModule actuator_module_;
  Modules::StateModule state_module_;
  Modules::OtaModule ota_module_;

  std::array<Module*, 5> modules_;

  void InitServices();
  void InitModules();
  void DispatchEvent(const Event& event);
  static void HeartbeatTask(Context& ctx, uint32_t now_ms);
};

}
