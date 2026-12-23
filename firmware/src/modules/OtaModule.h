/*
 * Chto v faile: obyavleniya modulya podtverzhdeniya OTA i rollback.
 * Rol v arhitekture: modules.
 * Naznachenie: publichnyi API i tipy dlya sloya modules.
 * Soderzhit: klassy, struktury i publichnye metody.
 */

#pragma once

#include "core/Module.h"
#include "services/ota/OtaInstaller.h"
#include "services/ota/OtaRollback.h"
#include "util/MqttCodec.h"

namespace Services {
class MqttService;
}

namespace Modules {
class ActuatorModule;
}

namespace Modules {

class OtaModule : public Core::Module {
 public:
  class Rebooter {
   public:
    virtual ~Rebooter() {}
    virtual void Restart() = 0;
  };

  /**
   * Init modula OTA.
   * @param ctx Kontekst s servisami i hranilishchem.
   */
  void Init(Core::Context& ctx) override;
  /**
   * Obrabotka sobytiy (esli nuzhno).
   * @param ctx Kontekst s zavisimostyami modula.
   * @param event Sobytie dlya obrabotki.
   */
  void OnEvent(Core::Context& ctx, const Core::Event& event) override;
  /**
   * Periodicheskiy tick podtverzhdeniya OTA.
   * @param ctx Kontekst s zavisimostyami modula.
   * @param now_ms Tekuschee vremya v millisekundah.
   */
  void OnTick(Core::Context& ctx, uint32_t now_ms) override;
  /**
   * Pomechaet proshivku kak pending dlya rollback logiki.
   * @param now_ms Tekuschee vremya v millisekundah.
   */
  void MarkPending(uint32_t now_ms);
  bool BlocksPump() const;
  bool InstallQueuedForTick() const { return pending_result_ == PendingResult::kQueued; }

  /**
   * Zagruzhaet i ustanavlivaet OTA po proverennoy komande.
   */
  bool StartUpdate(const char* url, const char* version, const char* sha256,
                   const char* correlation_id);

  void SetInstaller(Services::OtaInstaller* installer);
  void SetRebooter(Rebooter* rebooter);

 private:
  enum class PendingResult {
    kNone = 0,
    kQueued,
    kFailure,
    kRestart
  };

  bool SendAck(const char* correlation_id, const char* result, const char* status,
               const char* version, const char* reason);
  void InstallQueued(uint32_t now_ms);
  void ClearPendingResult();
  void RestartUpdatedFirmware();

  Services::MqttService* mqtt_ = nullptr;
  Modules::ActuatorModule* actuator_ = nullptr;
  const char* device_id_ = nullptr;
  Services::OtaRollback rollback_{};
  Services::PlatformOtaInstaller default_installer_{};
  Services::OtaInstaller* installer_ = nullptr;
  Rebooter* rebooter_ = nullptr;
  bool boot_checked_ = false;
  PendingResult pending_result_ = PendingResult::kNone;
  uint32_t pending_since_ms_ = 0;
  char pending_correlation_id_[Util::kCorrelationIdMax]{};
  char pending_version_[Util::kFirmwareVersionMax]{};
  char pending_url_[Util::kOtaUrlMax]{};
  char pending_sha_[Util::kSha256HexMax]{};
  char pending_reason_[96]{};

#if defined(ARDUINO)
  class EspRebooter : public Rebooter {
   public:
    void Restart() override;
  };

  EspRebooter default_rebooter_{};
#endif
};

}
