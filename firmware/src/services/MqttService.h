/*
 * Chto v faile: obyavleniya MQTT servisa i svyazi s event queue.
 * Rol v arhitekture: services.
 * Naznachenie: publichnyi API i tipy dlya sloya services.
 * Soderzhit: klassy, struktury i publichnye metody.
 */

#pragma once
#include <memory>

#include <cstddef>
#include <cstdint>
#include "core/Context.h"
#include "core/EventQueue.h"
#include "services/MqttCredentialConfig.h"
#include "services/LocalBrokerProfile.h"

#if defined(ARDUINO)
#include <PubSubClient.h>
#include <WiFiClientSecure.h>
#endif

namespace Services {

enum class MqttConnectionStatus {
  kNotConfigured = 0,
  kWaitingWifi,
  kWaitingTime,
  kConnecting,
  kConnected,
  kAuthFailed,
  kTlsFailed
};

class MqttService {
 public:
  // Tip callback dlya perehvata publikacii v testah.
  using PublishHook = void (*)(const char* topic, const char* payload, bool retain, int qos);

  /**
   * Sozdaet MQTT servis.
   */
  MqttService();

  /**
   * Init servisa MQTT.
   * @param ctx Kontekst s ocheredyu sobytiy.
   */
  void Init(Core::Context& ctx);
  /**
   * Publikuet soobshchenie v MQTT.
   * @param topic MQTT topik.
   * @param payload MQTT payload.
   * @param retain Flag retained.
   * @param qos Uroven QoS.
   */
  bool Publish(const char* topic, const char* payload, bool retain, int qos);
  /**
   * Podpisyvaetsya na topik.
   * @param topic MQTT topik.
   * @param qos Uroven QoS.
   */
  bool Subscribe(const char* topic, int qos);
  /**
   * Proveryaet sostoyanie podklyucheniya.
   */
  bool IsConnected();
  /**
   * Zakryvaet MQTTS transport pered HTTPS OTA, chtoby osvobodit TLS pamyat.
   */
  void DisconnectForOta();
  /**
   * Obrabatyvaet MQTT loop (Arduino).
   */
  void Loop();
  /**
   * Ustanavlivaet sostoyanie Wi-Fi dlya gate MQTT.
   * @param ready Flag GOT_IP dlya STA.
   */
  void SetWifiReady(bool ready);
  /**
   * Vozvrashaet tekuschee sostoyanie MQTT avtomata.
   */
  MqttConnectionStatus GetStatus() const;
  uint32_t ConnectionGeneration() const { return connection_generation_; }
  /**
   * Vozvrashaet imya tekushchego sostoyaniya MQTT.
   */
  const char* GetStatusName() const;
  /**
   * Vozvrashaet bezopasnoe opisanie prichiny sostoyaniya.
   */
  const char* GetStatusReason() const;
  /**
   * Vozvrashaet publichnyi MQTT host.
   */
  const char* GetHost() const;
  /**
   * Vozvrashaet publichnyi MQTT port.
   */
  uint16_t GetPort() const;
  /**
   * Priznak obyazatelnogo TLS.
   */
  bool IsTls() const;
  BrokerMode GetBrokerMode() const { return profile_.mode; }
  bool IsLocalRoute() const { return route_.UsesLocal(); }
  bool IsFallbackRoute() const { return route_.IsCloudFallback(); }
  uint32_t PolicyRevision() const { return profile_.policy_revision; }
  bool ApplyBrokerPolicy(BrokerMode mode, uint32_t revision);
  bool SaveLocalProfile(const char* document);
  bool SelectBrokerMode(BrokerMode mode);
  bool AcceptsInbound(const Core::Event& event) const;

#if defined(UNIT_TEST)
  /**
   * Ustanavlivaet sostoyanie podklyucheniya dlya testov.
   * @param connected Flag podklyucheniya.
   */
  void SetConnectedForTests(bool connected);
  /**
   * Ustanavlivaet hook dlya publikacii v testah.
   * @param hook Ukazatel na callback publikacii.
   */
  void SetPublishHook(PublishHook hook);
  /**
   * Vstavlyaet soobshchenie v ochered sobytiy.
   * @param topic MQTT topik.
   * @param payload MQTT payload.
   */
  void InjectMessage(const char* topic, const char* payload);
  /**
   * Priznak uspeshnoy zagruzki credentials dlya testov.
   */
  bool IsConfiguredForTests() const;
#endif

 private:
#if defined(ARDUINO)
  bool TryConnect(uint32_t now_ms);
  bool StorePendingSub(const char* topic, int qos);
  void SubscribePending(uint32_t now_ms);
  void HandleMessage(char* topic, uint8_t* payload, unsigned int length);
  static void OnMessageThunk(char* topic, uint8_t* payload, unsigned int length);
#endif
  void PushEvent(const char* topic, const char* payload);
  bool RouteHasRequiredTime() const;
  void UpdateWaitingStatus();
  void ReloadRoute(bool keep_local_connection);
  void CloseRoute();
  bool PumpActive() const;

  Core::EventQueue* event_queue_ = nullptr;
  StorageService* storage_ = nullptr;
  TimeService* time_service_ = nullptr;
  const char* device_id_ = nullptr;
  uint32_t last_attempt_ms_ = 0;
  bool last_connected_ = false;
  bool connected_ = false;
  bool wifi_ready_ = false;
  uint32_t last_skip_log_ms_ = 0;
  uint32_t last_subscribe_attempt_ms_ = 0;
  MqttConnectionStatus status_ = MqttConnectionStatus::kNotConfigured;
  uint32_t connection_generation_ = 0;
  const char* status_reason_ = "mqtt.json missing";
  bool config_ready_ = false;
  MqttCredentialConfig credential_{};
  bool cloud_ready_ = false;
  LocalBrokerProfile profile_{};
  BrokerSelection route_{};
  Modules::ActuatorModule* actuator_ = nullptr;
  uint32_t route_generation_ = 0;
  uint32_t last_local_probe_ms_ = 0;

#if defined(ARDUINO)
  static constexpr size_t kPendingTopicMax = 128;
  static constexpr size_t kMaxPendingSubs = 4;
  struct PendingSub {
    char topic[kPendingTopicMax];
    int qos;
    bool used;
  };

  static MqttService* active_instance_;
  class BrokerTlsClient final : public WiFiClientSecure {
   public:
    void SelectTrust(const char* ca, bool local);
    int connect(const char* host, uint16_t port) override;

   private:
    bool local_profile_ = false;
  };
  BrokerTlsClient wifi_client_;
  PubSubClient mqtt_client_;
  std::unique_ptr<char[]> pending_enrollment_;
  PendingSub pending_subs_[kMaxPendingSubs]{};
#if defined(DEBUG_MQTT_DIAG)
  // Schetchik diagnosticheskih publikacij.
  uint32_t diag_seq_ = 0;
  // Sleduyuschee vremya diagnosticheskoy publikacii.
  uint32_t diag_next_ms_ = 0;
#endif
#endif

#if defined(UNIT_TEST)
  PublishHook publish_hook_ = nullptr;
#endif
};

}
