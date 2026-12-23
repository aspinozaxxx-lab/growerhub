/*
 * Chto v faile: realizaciya modulya podtverzhdeniya OTA i rollback.
 * Rol v arhitekture: modules.
 * Naznachenie: logika i vzaimodeistvie komponenta v sloe modules.
 * Soderzhit: realizacii metodov i vspomogatelnye funkcii.
 */

#include "modules/OtaModule.h"

#include <cstring>
#include <cstdio>

#include "core/Context.h"
#include "modules/ActuatorModule.h"
#include "services/MqttService.h"
#include "services/Topics.h"
#include "util/Logger.h"
#include "util/MqttCodec.h"

#if defined(ARDUINO)
#include <Arduino.h>
#include <esp_ota_ops.h>
#endif

namespace Modules {

namespace {
static const uint32_t kRestartAckTimeoutMs = 15000;
}

static void RollbackHandler() {
#if defined(ARDUINO)
  esp_ota_mark_app_invalid_rollback_and_reboot();
#else
  Util::Logger::Info("ota rollback requested");
#endif
}

void OtaModule::Init(Core::Context& ctx) {
  mqtt_ = ctx.mqtt;
  actuator_ = ctx.actuator;
  device_id_ = ctx.device_id;
  installer_ = &default_installer_;
#if defined(ARDUINO)
  rebooter_ = &default_rebooter_;
#endif
  rollback_.Init(ctx.storage);
  rollback_.SetRollbackHandler(&RollbackHandler);
#if defined(ARDUINO)
  esp_ota_img_states_t image;
  if (!rollback_.IsPending() &&
      esp_ota_get_state_partition(esp_ota_get_running_partition(), &image) == ESP_OK &&
      image == ESP_OTA_IMG_PENDING_VERIFY) rollback_.MarkPending(0);
#endif
  boot_checked_ = false;
  ClearPendingResult();
  Util::Logger::Info("init OtaModule");
}

void OtaModule::OnEvent(Core::Context& ctx, const Core::Event& event) {
  (void)ctx;
  (void)event;
}

void OtaModule::OnTick(Core::Context& ctx, uint32_t now_ms) {
  (void)ctx;
  if (pending_result_ == PendingResult::kQueued) {
    InstallQueued(now_ms);
    return;
  }
  if (pending_result_ == PendingResult::kFailure) {
    if (mqtt_ && mqtt_->IsConnected()
        && SendAck(
            pending_correlation_id_,
            "error",
            "failed",
            pending_version_,
            pending_reason_)) {
      ClearPendingResult();
    }
    return;
  }
  if (pending_result_ == PendingResult::kRestart) {
    if (mqtt_ && mqtt_->IsConnected()
        && SendAck(
            pending_correlation_id_,
            "accepted",
            "restarting",
            pending_version_,
            nullptr)) {
      RestartUpdatedFirmware();
      return;
    }
    if (static_cast<int32_t>(now_ms - pending_since_ms_)
        >= static_cast<int32_t>(kRestartAckTimeoutMs)) {
      Util::Logger::Info("[OTA] restarting without MQTT ack after timeout");
      RestartUpdatedFirmware();
    }
    return;
  }
  if (!boot_checked_) {
    rollback_.OnBoot(now_ms);
    boot_checked_ = true;
  }
  rollback_.CheckTimeout(now_ms);
  if (!rollback_.IsPending() || rollback_.IsRollbackRequested()) {
    return;
  }
  if (mqtt_ && mqtt_->IsConnected() && actuator_ && actuator_->GuardReady()) {
#if defined(ARDUINO)
    if (esp_ota_mark_app_valid_cancel_rollback() != ESP_OK) return;
#endif
    rollback_.ConfirmBoot();
    return;
  }
}

bool OtaModule::BlocksPump() const {
  return rollback_.IsPending() || pending_result_ == PendingResult::kQueued ||
         pending_result_ == PendingResult::kRestart;
}

void OtaModule::MarkPending(uint32_t now_ms) {
  rollback_.MarkPending(now_ms);
}

bool OtaModule::StartUpdate(const char* url, const char* version, const char* sha256,
                            const char* correlation_id) {
  if (!installer_ || !url || !sha256 || !version || !correlation_id || !*correlation_id ||
      std::strlen(url) >= sizeof(pending_url_) || std::strlen(sha256) != sizeof(pending_sha_) - 1 ||
      std::strlen(version) >= sizeof(pending_version_) || std::strlen(correlation_id) >= sizeof(pending_correlation_id_)) {
    return false;
  }
  if (pending_result_ != PendingResult::kNone || rollback_.IsPending()) {
    SendAck(correlation_id, "declined", "failed", version, "ota_busy");
    return false;
  }
  if (actuator_ && actuator_->IsPumpRunning()) {
    SendAck(correlation_id, "declined", "failed", version, "pump_running");
    return false;
  }
  if (!mqtt_ || !mqtt_->IsConnected()) {
    return false;
  }

  if (mqtt_->GetBrokerMode() == Services::BrokerMode::kAutonomous) {
    SendAck(correlation_id, "declined", "failed", version, "autonomous_mode");
    return false;
  }
  if (!SendAck(correlation_id, "accepted", "downloading", version, nullptr)) {
    return false;
  }
  // K sleduyushchemu tiku stek MQTT i bufer razbora komandy osvobozhdeny.
  std::strcpy(pending_url_, url);
  std::strcpy(pending_sha_, sha256);
  std::strcpy(pending_version_, version);
  std::strcpy(pending_correlation_id_, correlation_id);
  pending_result_ = PendingResult::kQueued;
  return true;
}

void OtaModule::InstallQueued(uint32_t now_ms) {
  const char* failure = nullptr;
  if (actuator_ && actuator_->IsPumpRunning()) {
    failure = "pump_running";
  } else if (mqtt_->GetBrokerMode() == Services::BrokerMode::kAutonomous) {
    failure = "autonomous_mode";
  } else {
    mqtt_->DisconnectForOta();
    const auto result = installer_->Install(pending_url_, pending_sha_);
    if (result != Services::OtaInstallResult::kOk) failure = Services::OtaInstallResultReason(result);
  }
#if defined(ARDUINO)
  now_ms = millis();
#endif
  pending_since_ms_ = now_ms;
  if (failure) {
    std::snprintf(pending_reason_, sizeof(pending_reason_), "%s", failure);
    pending_result_ = PendingResult::kFailure;
    return;
  }
  rollback_.MarkPending(now_ms);
  pending_result_ = PendingResult::kRestart;
}

void OtaModule::SetInstaller(Services::OtaInstaller* installer) {
  installer_ = installer;
}

void OtaModule::SetRebooter(Rebooter* rebooter) {
  rebooter_ = rebooter;
}

bool OtaModule::SendAck(const char* correlation_id, const char* result, const char* status,
                        const char* version, const char* reason) {
  if (!mqtt_ || !mqtt_->IsConnected()) {
    return false;
  }
  char topic[128];
  if (!Services::Topics::BuildAckTopic(topic, sizeof(topic), device_id_)) {
    return false;
  }
  char payload[320];
  if (!Util::BuildOtaAck(
          correlation_id, result, status, version, reason, payload, sizeof(payload))) {
    return false;
  }
  return mqtt_->Publish(topic, payload, false, 0);
}

void OtaModule::ClearPendingResult() {
  pending_result_ = PendingResult::kNone;
  pending_since_ms_ = 0;
  pending_correlation_id_[0] = '\0';
  pending_version_[0] = '\0';
  pending_reason_[0] = '\0';
  pending_url_[0] = '\0';
  pending_sha_[0] = '\0';
}

void OtaModule::RestartUpdatedFirmware() {
  if (!rebooter_) {
    return;
  }
  ClearPendingResult();
  Util::Logger::Info("[OTA] firmware verified, restarting");
#if defined(ARDUINO)
  delay(250);
#endif
  rebooter_->Restart();
}

#if defined(ARDUINO)
void OtaModule::EspRebooter::Restart() {
  ESP.restart();
}
#endif

}
