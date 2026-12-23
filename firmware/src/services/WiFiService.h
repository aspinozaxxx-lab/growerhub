/*
 * Chto v faile: obyavleniya servisa upravleniya Wi-Fi i AP.
 * Rol v arhitekture: services.
 * Naznachenie: publichnyi API i tipy dlya sloya services.
 * Soderzhit: klassy, struktury i publichnye metody.
 */

#pragma once

#include <cstddef>
#include <cstdint>

#include "core/Context.h"
#include "core/EventQueue.h"

namespace Services {

// Sohranyaem vmestimost spiska iz prezhnih versii.
static const size_t kWifiMaxNetworks = 15;
// Maksimalnaya dlina SSID.
static const size_t kWifiSsidMaxLen = 32;
// Maksimalnaya dlina parolya.
static const size_t kWifiPasswordMaxLen = 64;

struct WiFiNetwork {
  // SSID seti.
  char ssid[kWifiSsidMaxLen + 1];
  // Parol seti.
  char password[kWifiPasswordMaxLen + 1];
};

struct WiFiNetworkList {
  // Kolichestvo zapisei v spiske.
  size_t count;
  // Spisok setei.
  WiFiNetwork entries[kWifiMaxNetworks];
};

class WiFiService {
 public:
  /**
   * Init servisa Wi-Fi.
   * @param ctx Kontekst s hranilishchem i ocheredyu sobytiy.
   */
  void Init(Core::Context& ctx);
  /**
   * Periodicheskiy loop Wi-Fi logiki.
   * @param ctx Kontekst s zavisimostyami servisa.
   * @param now_ms Tekuschee vremya v millisekundah.
   */
  void Loop(Core::Context& ctx, uint32_t now_ms);
  /**
   * Obrabotka sobytiy iz ocheredi.
   * @param ctx Kontekst s zavisimostyami servisa.
   * @param event Sobytie dlya obrabotki.
   */
  void OnEvent(Core::Context& ctx, const Core::Event& event);
  /**
   * Vozvrashaet predpochtennyi spisok setei.
   */
  WiFiNetworkList GetPreferredNetworks() const;
#if defined(UNIT_TEST)
  void SetStationForTests(const char* ssid, const char* password);
#endif
  bool OpenOwnerSetup(char (&key)[33]);
  bool IsOwnerApActive() const { return ap_started_ && owner_ap_; }
  bool StationOnline() const;
  bool HasSetupClient() const;
  void RestartRadio(Core::Context& ctx);
  /**
   * Parsit wifi.json v spisok setei.
   */
  static bool ParseWifiConfig(const char* json,
                              WiFiNetworkList& out,
                              uint32_t* schema_version = nullptr);

 private:
  enum class StaState {
    kIdle,
    kConnecting,
    kConnected,
  };

  bool LoadUserNetworks(WiFiNetworkList& out, uint32_t& schema_version) const;
  static bool ExtractStringField(const char* start,
                                 const char* limit,
                                 const char* key,
                                 char* out,
                                 size_t out_size);
  void StartStaConnect(uint32_t now_ms);
  void StartAccessPoint();

  StorageService* storage_ = nullptr;
  Core::EventQueue* event_queue_ = nullptr;
  const char* device_id_ = nullptr;
  WiFiNetworkList preferred_{};
  WiFiNetwork station_at_boot_{};
  size_t sta_index_ = 0;
  uint32_t last_attempt_ms_ = 0;
  uint32_t last_ap_check_ms_ = 0;
  StaState sta_state_ = StaState::kIdle;
  char last_attempt_ssid_[kWifiSsidMaxLen + 1] = {};
  // Bufer konfiguracii v staticheskoj pamyati, chtoby ne perepolnyat stack ESP32.
  mutable char config_json_buf_[2048] = {};
  bool ap_started_ = false;
  bool owner_ap_ = false;
  int last_status_ = -1;
};

}
