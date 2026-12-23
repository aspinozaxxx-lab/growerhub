/*
 * Chto v faile: realizaciya orkestratora init i tick dlya servisov i moduley.
 * Rol v arhitekture: core.
 * Naznachenie: logika i vzaimodeistvie komponenta v sloe core.
 * Soderzhit: realizacii metodov i vspomogatelnye funkcii.
 */

#include "core/AppRuntime.h"

#include "config/HardwareProfile.h"
#include "services/Topics.h"
#include "util/Logger.h"

#if defined(ARDUINO)
#include <Arduino.h>
#if defined(ESP32)
#include <esp_heap_caps.h>
#include <esp_task_wdt.h>
#endif
#endif

#if !defined(ARDUINO)
namespace {
class ZeroMacProvider : public Services::ChipIdProvider {
 public:
  bool ReadMac(uint8_t mac[6]) override {
    if (!mac) {
      return false;
    }
    for (int i = 0; i < 6; ++i) {
      mac[i] = 0;
    }
    return true;
  }
};
}
#endif

namespace Core {

#if defined(ARDUINO)
void AppRuntime::RestartSafely(bool stalled) {
  actuator_module_.InhibitForReset();
  Services::PumpDiagnostics::BeforeRestart(stalled);
  esp_restart();
}

// U setevyh klientov i ocheredi odin vladelec. Zashchita ne zhdet ih blokirovok.
void AppRuntime::Supervise(void* arg) {
  auto* runtime = static_cast<AppRuntime*>(arg);
  const bool watched = esp_task_wdt_add(nullptr) == ESP_OK;
  for (;;) {
    if (runtime->health_.Stalled(millis())) runtime->RestartSafely(true);
    if (watched) esp_task_wdt_reset();
    vTaskDelay(pdMS_TO_TICKS(500));
  }
}

// Log heap posle init servisov dlya diagnostiki prosadok pamyati.
static void LogHeap(const char* tag) {
#if defined(GH_DEBUG_WEB_HEAP)
  if (!tag) {
    return;
  }
  const uint32_t free_heap = ESP.getFreeHeap();
#if defined(ESP32)
  const uint32_t min_heap = ESP.getMinFreeHeap();
  const size_t largest = heap_caps_get_largest_free_block(MALLOC_CAP_8BIT);
  char log_buf[160];
  std::snprintf(log_buf,
                sizeof(log_buf),
                "[HEAP] %s free=%lu min=%lu largest=%u",
                tag,
                static_cast<unsigned long>(free_heap),
                static_cast<unsigned long>(min_heap),
                static_cast<unsigned int>(largest));
#else
  char log_buf[128];
  std::snprintf(log_buf,
                sizeof(log_buf),
                "[HEAP] %s free=%lu",
                tag,
                static_cast<unsigned long>(free_heap));
#endif
  Util::Logger::Info(log_buf);
#else
  (void)tag;
#endif
}
#endif

void AppRuntime::Init() {
  Util::Logger::Init();
  #if defined(GH_HW_PROFILE_ESP32C3_SUPERMINI)
    Util::Logger::Info("START GROVIKA MINI ESP32-C3 CONFIG");
  #endif
  
  context_.scheduler = &scheduler_;
  context_.event_queue = &event_queue_;
  context_.mqtt = &mqtt_service_;
  
  context_.storage = &storage_service_;
  context_.pump_diagnostics = &pump_diagnostics_;
  context_.time = &time_service_;
  context_.actuator = &actuator_module_;
  context_.sensor_hub = &sensor_hub_module_;
  context_.state = &state_module_;
  context_.ota = &ota_module_;
  context_.wifi = &wifi_service_;
  context_.hardware = &Config::GetHardwareProfile();
  
#if defined(ARDUINO)
  Services::EfuseMacProvider mac_provider;
#else
  ZeroMacProvider mac_provider;
#endif
  device_identity_.Init(mac_provider);
  context_.device_id = device_identity_.GetDeviceId();

#if defined(ARDUINO)
  health_.Progress(millis());
  if (xTaskCreate(Supervise, "ghSafety", 3584, this, 3, nullptr) != pdPASS) {
    actuator_module_.InhibitForReset();
    Util::Logger::Info("[GUARD] supervisor unavailable");
  }
#endif
  InitServices();
#if defined(ARDUINO)
  LogHeap("after_init_services");
#endif
  InitModules();
  scheduler_.AddPeriodic("heartbeat", 60000, &AppRuntime::HeartbeatTask);

  char cmd_topic[128];
  if (context_.device_id && Services::Topics::BuildCmdTopic(cmd_topic, sizeof(cmd_topic), context_.device_id)) {
    mqtt_service_.Subscribe(cmd_topic, 1);
  }
}

void AppRuntime::Tick() {
  using Stage = Services::PumpDiagnostics::Stage;
  pump_diagnostics_.Mark(Stage::Mqtt);
  mqtt_service_.Loop();

  uint32_t now_ms = 0;
#if defined(ARDUINO)
  now_ms = millis();
#else
  static uint32_t fake_now_ms = 0;
  fake_now_ms += 10;
  now_ms = fake_now_ms;
#endif

  pump_diagnostics_.Mark(Stage::Network);
  scheduler_.Tick(context_, now_ms);
  time_service_.Loop(context_, now_ms);

  wifi_service_.Loop(context_, now_ms);
  pump_diagnostics_.Mark(Stage::Web);
  web_config_service_.Loop(context_);

  pump_diagnostics_.Mark(Stage::Command);
  Event event;
  while (event_queue_.Pop(event)) {
    DispatchEvent(event);
  }

  pump_diagnostics_.Mark(Stage::Modules);
#if defined(ARDUINO)
  now_ms = millis();
  health_.Progress(now_ms, ota_module_.InstallQueuedForTick());
#endif
  for (size_t i = 0; i < modules_.size(); ++i) {
    if (modules_[i] != nullptr) {
      modules_[i]->OnTick(context_, now_ms);
    }
  }

  // Povtornyi loop ne daet obrabotke modulei otlozhit vhodjashchuyu stop-komandu.
  pump_diagnostics_.Mark(Stage::Mqtt);
  mqtt_service_.Loop();
#if defined(ARDUINO)
  const uint32_t done = millis();
  health_.Progress(done);
  if (done - last_health_ms_ >= 1000u) {
    last_health_ms_ = done;
    const bool busy = actuator_module_.IsPumpRunning() || ota_module_.BlocksPump() ||
                      wifi_service_.HasSetupClient();
    const auto action = health_.Observe(done, wifi_service_.StationOnline(),
        mqtt_service_.GetStatus() == Services::MqttConnectionStatus::kConnected, busy);
    if (action == RuntimeHealth::Action::Restart) RestartSafely(false);
    if (action == RuntimeHealth::Action::Radio) {
      mqtt_service_.SetWifiReady(false);
      wifi_service_.RestartRadio(context_);
    }
  }
#endif
}

void AppRuntime::InitServices() {
  storage_service_.Init(context_);
  pump_diagnostics_.Init(storage_service_);
  mqtt_service_.Init(context_);
  time_service_.Init(context_);
  wifi_service_.Init(context_);
  web_config_service_.Init(context_);
}

void AppRuntime::InitModules() {
  modules_ = {{&command_router_module_,
               &sensor_hub_module_,
               &actuator_module_,
               &state_module_,
               &ota_module_}};

  for (size_t i = 0; i < modules_.size(); ++i) {
    modules_[i]->Init(context_);
  }
}

void AppRuntime::DispatchEvent(const Event& event) {
  if (!mqtt_service_.AcceptsInbound(event)) return;
  if (event.type == Core::EventType::kWifiStaUp) {
    mqtt_service_.SetWifiReady(true);
  } else if (event.type == Core::EventType::kWifiStaDown) {
    mqtt_service_.SetWifiReady(false);
  }
  wifi_service_.OnEvent(context_, event);
  for (size_t i = 0; i < modules_.size(); ++i) {
    modules_[i]->OnEvent(context_, event);
  }
}

void AppRuntime::HeartbeatTask(Context& ctx, uint32_t now_ms) {
  (void)ctx;
  (void)now_ms;
  Util::Logger::Info("runtime heartbeat");
}

}
