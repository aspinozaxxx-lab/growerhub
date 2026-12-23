/*
 * Chto v faile: realizaciya MQTT servisa i svyazi s event queue.
 * Rol v arhitekture: services.
 * Naznachenie: logika i vzaimodeistvie komponenta v sloe services.
 * Soderzhit: realizacii metodov i vspomogatelnye funkcii.
 */

#include "services/MqttService.h"

#include <cstdio>
#include <cstring>
#include <ctime>
#include <cstdlib>
#include <string>

#include "config/MqttTlsTrust.h"
#include "core/EventQueue.h"
#include "services/StorageService.h"
#include "services/TimeService.h"
#include "modules/ActuatorModule.h"
#include "services/Topics.h"
#include "util/Logger.h"

#if defined(ARDUINO)
#include <Arduino.h>
#endif

namespace Services {

namespace {
static const char* kMqttHost = "growerhub.ru";
static const uint16_t kMqttPort = 8883;

static const uint32_t kReconnectIntervalMs = 5000;
static const uint32_t kSubscribeRefreshIntervalMs = 30000;
#if defined(DEBUG_MQTT_DIAG)
// Interval publikacii diagnosticheskih soobshcheniy.
static const uint32_t kDiagIntervalMs = 10000;
#endif

static const char* MqttRcToString(int rc) {
  switch (rc) {
    case -4:
      return "connection_timeout";
    case -3:
      return "connection_lost";
    case -2:
      return "connect_failed";
    case -1:
      return "disconnected";
    case 0:
      return "connected";
    case 1:
      return "bad_protocol";
    case 2:
      return "bad_client_id";
    case 3:
      return "unavailable";
    case 4:
      return "bad_credentials";
    case 5:
      return "unauthorized";
    default:
      return "unknown";
  }
}

static const char* MqttStatusToString(MqttConnectionStatus status) {
  switch (status) {
    case MqttConnectionStatus::kNotConfigured:
      return "NOT_CONFIGURED";
    case MqttConnectionStatus::kWaitingWifi:
      return "WAITING_WIFI";
    case MqttConnectionStatus::kWaitingTime:
      return "WAITING_TIME";
    case MqttConnectionStatus::kConnecting:
      return "CONNECTING";
    case MqttConnectionStatus::kConnected:
      return "CONNECTED";
    case MqttConnectionStatus::kAuthFailed:
      return "AUTH_FAILED";
    case MqttConnectionStatus::kTlsFailed:
      return "TLS_FAILED";
    default:
      return "NOT_CONFIGURED";
  }
}
}

#if defined(ARDUINO)
MqttService* MqttService::active_instance_ = nullptr;

static int VerifyLocalBrokerDates(void*, mbedtls_x509_crt*, int, uint32_t* flags) {
  *flags &= ~(MBEDTLS_X509_BADCERT_EXPIRED | MBEDTLS_X509_BADCERT_FUTURE);
  return 0;
}

void MqttService::BrokerTlsClient::SelectTrust(const char* ca, bool local) {
  setCACert(ca);
  local_profile_ = local;
}

int MqttService::BrokerTlsClient::connect(const char* host, uint16_t port) {
  IPAddress peer;
  if (!peer.fromString(host) && !WiFi.hostByName(host, peer)) return 0;
  const uint32_t mask = WiFi.subnetMask();
  const bool private_peer = peer[0] == 10 || (peer[0] == 192 && peer[1] == 168) ||
                            (peer[0] == 172 && peer[1] >= 16 && peer[1] <= 31);
  const bool on_lan = mask && ((uint32_t(peer) ^ uint32_t(WiFi.localIP())) & mask) == 0;
  // Isklyuchenie tolko dlya dat; mbedTLS proverjaet podpis, imja i naznachenie sertifikata.
  const bool trust_local_dates = local_profile_ && private_peer && on_lan;
  mbedtls_ssl_set_verify(&sslclient->ssl_ctx, trust_local_dates ? VerifyLocalBrokerDates : nullptr, nullptr);
  return WiFiClientSecure::connect(peer, port, host, _CA_cert, nullptr, nullptr);
}
#endif

MqttService::MqttService()
#if defined(ARDUINO)
    : mqtt_client_(wifi_client_)
#endif
{}

void MqttService::Init(Core::Context& ctx) {
  event_queue_ = ctx.event_queue;
  storage_ = ctx.storage;
  time_service_ = ctx.time;
  actuator_ = ctx.actuator;
  device_id_ = ctx.device_id;
  last_attempt_ms_ = 0;
  last_connected_ = false;
  wifi_ready_ = false;
  last_skip_log_ms_ = 0;
  last_subscribe_attempt_ms_ = 0;
  status_ = MqttConnectionStatus::kNotConfigured;
  status_reason_ = "mqtt.json missing";
  config_ready_ = false;
  credential_ = MqttCredentialConfig{};
  Util::Logger::Info("[MQTT] init");

  const MqttCredentialLoadResult load_result =
      MqttCredentialConfigStore::Load(storage_, device_id_, &credential_);
  cloud_ready_ = load_result == MqttCredentialLoadResult::kOk;
  if (load_result == MqttCredentialLoadResult::kOk) {
    config_ready_ = true;
    status_ = MqttConnectionStatus::kWaitingWifi;
    status_reason_ = "waiting for Wi-Fi";
    Util::Logger::Info("[MQTT] credential config loaded");
  } else {
    status_reason_ = MqttCredentialConfigStore::Reason(load_result);
    char log_buf[160];
    std::snprintf(log_buf, sizeof(log_buf), "[MQTT] disabled reason=%s", status_reason_);
    Util::Logger::Info(log_buf);
  }
#if defined(ARDUINO)
  active_instance_ = this;
  mqtt_client_.setBufferSize(LocalBrokerProfile::kMaxDocument + Core::kMqttTopicMax + 16);
  mqtt_client_.setSocketTimeout(3);
  mqtt_client_.setCallback(MqttService::OnMessageThunk);
#endif
  ReloadRoute(false);
}

bool MqttService::Publish(const char* topic, const char* payload, bool retain, int qos) {
  if (!topic || !payload) {
    return false;
  }
#if defined(UNIT_TEST)
  if (publish_hook_) {
    publish_hook_(topic, payload, retain, qos);
    return true;
  }
#endif
#if defined(ARDUINO)
  const size_t payload_len = std::strlen(payload);
#if defined(MQTT_MAX_PACKET_SIZE)
  const size_t max_packet_size = MQTT_MAX_PACKET_SIZE;
#else
  const size_t max_packet_size = 0;
#endif
  const char* client_id = device_id_ ? device_id_ : "device";
  char log_buf[192];
  std::snprintf(log_buf,
                sizeof(log_buf),
                "[MQTT] publish host=%s port=%u client_id=%s user=%s",
                GetHost(),
                static_cast<unsigned int>(GetPort()),
                client_id,
                client_id);
  Util::Logger::Info(log_buf);
  std::snprintf(log_buf,
                sizeof(log_buf),
                "[MQTT] publish topic=%s qos=%d retained=%s",
                topic,
                qos,
                retain ? "true" : "false");
  Util::Logger::Info(log_buf);
  if (!mqtt_client_.connected()) {
    const int rc = mqtt_client_.state();
    std::snprintf(log_buf,
                  sizeof(log_buf),
                  "[MQTT] publish result ok=false rc=%d reason=%s ack=na",
                  rc,
                  MqttRcToString(rc));
    Util::Logger::Info(log_buf);
    std::snprintf(log_buf,
                  sizeof(log_buf),
                  "[MQTT] publish diag payload_len=%u max_packet=%u connected=false state=%d",
                  static_cast<unsigned int>(payload_len),
                  static_cast<unsigned int>(max_packet_size),
                  rc);
    Util::Logger::Info(log_buf);
    return false;
  }
  bool ok = false;
  if (qos <= 0) {
    ok = mqtt_client_.publish(topic, payload, retain);
  } else if (qos == 1) {
    ok = mqtt_client_.publish(topic, payload, retain);
  } else {
    ok = false;
  }
  const int rc = mqtt_client_.state();
  const char* ack_note = qos > 0 ? "na_pubsubclient" : "na_qos0";
  std::snprintf(log_buf,
                sizeof(log_buf),
                "[MQTT] publish result ok=%s rc=%d reason=%s ack=%s",
                ok ? "true" : "false",
                rc,
                MqttRcToString(rc),
                ack_note);
  Util::Logger::Info(log_buf);
  if (!ok) {
    std::snprintf(log_buf,
                  sizeof(log_buf),
                  "[MQTT] publish diag payload_len=%u max_packet=%u connected=%s state=%d",
                  static_cast<unsigned int>(payload_len),
                  static_cast<unsigned int>(max_packet_size),
                  mqtt_client_.connected() ? "true" : "false",
                  rc);
    Util::Logger::Info(log_buf);
  }
  return ok;
#else
  return connected_;
#endif
}

bool MqttService::Subscribe(const char* topic, int qos) {
  if (!topic) {
    return false;
  }
#if defined(ARDUINO)
  StorePendingSub(topic, qos);
  if (!mqtt_client_.connected()) {
    return false;
  }
  return mqtt_client_.subscribe(topic, qos);
#else
  (void)qos;
  return connected_;
#endif
}

bool MqttService::IsConnected() {
#if defined(ARDUINO)
  return mqtt_client_.connected();
#else
  return connected_;
#endif
}

void MqttService::DisconnectForOta() {
#if defined(ARDUINO)
  if (mqtt_client_.connected()) {
    mqtt_client_.disconnect();
  }
  wifi_client_.stop();
  last_connected_ = false;
  last_attempt_ms_ = 0;
  last_subscribe_attempt_ms_ = 0;
  status_ = MqttConnectionStatus::kConnecting;
  status_reason_ = "OTA HTTPS transport in progress";
  Util::Logger::Info("[MQTT] disconnected for OTA HTTPS transport");
#else
  connected_ = false;
#endif
}

MqttConnectionStatus MqttService::GetStatus() const {
  return status_;
}

const char* MqttService::GetStatusName() const {
  return MqttStatusToString(status_);
}

const char* MqttService::GetStatusReason() const {
  return status_reason_ ? status_reason_ : "";
}

const char* MqttService::GetHost() const {
  return route_.UsesLocal() ? profile_.host : kMqttHost;
}

uint16_t MqttService::GetPort() const {
  return route_.UsesLocal() ? profile_.port : kMqttPort;
}

bool MqttService::IsTls() const {
  return true;
}

bool MqttService::PumpActive() const {
  return actuator_ && actuator_->IsPumpRunning();
}

void MqttService::CloseRoute() {
  ++route_generation_;
#if defined(ARDUINO)
  if (mqtt_client_.connected()) mqtt_client_.disconnect();
  wifi_client_.stop();
#endif
  connected_ = false;
  last_connected_ = false;
  last_attempt_ms_ = 0;
  last_subscribe_attempt_ms_ = 0;
}

void MqttService::ReloadRoute(bool keep_local_connection) {
  if (!keep_local_connection) CloseRoute();
  profile_.Load(storage_, device_id_);
  route_.SetMode(profile_.mode);
  config_ready_ = route_.UsesLocal() || (profile_.mode == BrokerMode::kCloud && cloud_ready_);
  if (!config_ready_) {
    status_ = MqttConnectionStatus::kNotConfigured;
    if (profile_.mode == BrokerMode::kUnavailable) status_reason_ = "broker profile invalid";
  } else if (!keep_local_connection) {
    status_ = MqttConnectionStatus::kWaitingWifi;
    status_reason_ = "waiting for network";
  }
  if (time_service_) time_service_->SetNetworkTimeHost(route_.UsesLocal() ? profile_.host : nullptr,
      profile_.mode == BrokerMode::kReliable);
}

bool MqttService::SaveLocalProfile(const char* document) {
  if (PumpActive()) return false;
  if (!LocalBrokerProfile::Save(storage_, document, device_id_)) return false;
  ReloadRoute(false);
  return config_ready_;
}

bool MqttService::SelectBrokerMode(BrokerMode mode) {
  if (mode == BrokerMode::kUnavailable || (mode == BrokerMode::kCloud && !cloud_ready_)) return false;
  if (mode == profile_.mode) return config_ready_;
  const bool keep_local = route_.UsesLocal() && mode != BrokerMode::kCloud;
  if ((!keep_local && PumpActive()) || !LocalBrokerProfile::ChangeMode(storage_, device_id_, mode)) return false;
  ReloadRoute(keep_local);
  return config_ready_;
}

bool MqttService::AcceptsInbound(const Core::Event& event) const {
  return event.type != Core::EventType::kMqttMessage || event.value == route_generation_;
}

bool MqttService::ApplyBrokerPolicy(BrokerMode mode, uint32_t revision) {
  if (!revision || revision < profile_.policy_revision || mode == BrokerMode::kUnavailable) return false;
  if (revision == profile_.policy_revision) return mode == profile_.mode;
  const bool uses_local = route_.UsesLocal();
  const bool to_cloud = uses_local && profile_.mode == BrokerMode::kReliable &&
                        mode == BrokerMode::kCloud && cloud_ready_;
  const bool to_local = !uses_local && profile_.mode == BrokerMode::kCloud &&
                        mode == BrokerMode::kReliable && profile_.host[0];
  const bool stay_local = uses_local && mode != BrokerMode::kCloud;
  if (!(stay_local || to_cloud || to_local) || (!stay_local && PumpActive())) return false;
  if (!LocalBrokerProfile::ChangeMode(storage_, device_id_, mode, revision, to_cloud)) return false;
  ReloadRoute(stay_local);
  return config_ready_ && profile_.mode == mode && profile_.policy_revision == revision;
}

void MqttService::Loop() {
#if defined(ARDUINO)
  if (pending_enrollment_) {
    auto enrollment = std::move(pending_enrollment_);
    const auto utc = static_cast<uint32_t>(std::time(nullptr));
    char previous[16]{};
    storage_->ReadFile("/cfg/broker-enrolled", previous, sizeof(previous));
    if (profile_.mode == BrokerMode::kCloud && cloud_ready_ && !PumpActive() &&
        LocalBrokerProfile::IsFreshEnrollment(enrollment.get(), device_id_, utc, std::strtoul(previous, nullptr, 10))) {
      char timestamp[16];
      std::snprintf(timestamp, sizeof(timestamp), "%lu", static_cast<unsigned long>(utc));
      if (storage_->WriteFileAtomic("/cfg/broker-enrolled", timestamp)) SaveLocalProfile(enrollment.get());
    }
    return;
  }
  const uint32_t now_ms = millis();
  if (!config_ready_) {
    status_ = MqttConnectionStatus::kNotConfigured;
    return;
  }
  if (!wifi_ready_) {
    status_ = MqttConnectionStatus::kWaitingWifi;
    status_reason_ = "waiting for Wi-Fi";
    if (last_skip_log_ms_ == 0 ||
        static_cast<int32_t>(now_ms - last_skip_log_ms_) >= static_cast<int32_t>(kReconnectIntervalMs)) {
      Util::Logger::Info("[NET] wifi not ready -> skip mqtt");
      last_skip_log_ms_ = now_ms;
    }
    return;
  }
  if (route_.IsCloudFallback() && !PumpActive() && now_ms - last_local_probe_ms_ >= 60000) {
    last_local_probe_ms_ = now_ms;
    WiFiClient probe;
    if (probe.connect(profile_.host, profile_.port, 250)) {
      probe.stop();
      CloseRoute();
      route_.PreferLocal();
    }
  }
  if (!RouteHasRequiredTime()) {
    status_ = MqttConnectionStatus::kWaitingTime;
    status_reason_ = "waiting for valid system time";
    if (last_skip_log_ms_ == 0 ||
        static_cast<int32_t>(now_ms - last_skip_log_ms_) >= static_cast<int32_t>(kReconnectIntervalMs)) {
      Util::Logger::Info("[MQTT] valid system time required for TLS");
      last_skip_log_ms_ = now_ms;
    }
    return;
  }
  last_skip_log_ms_ = 0;
  const bool connected = mqtt_client_.connected() && mqtt_client_.loop();
  if (connected) {
    status_ = MqttConnectionStatus::kConnected;
    status_reason_ = "connected";
    if (last_subscribe_attempt_ms_ == 0 ||
        now_ms - last_subscribe_attempt_ms_ >= kSubscribeRefreshIntervalMs) {
      SubscribePending(now_ms);
    }
  }
  if (!connected && last_connected_) {
    wifi_client_.stop();
    const int rc = mqtt_client_.state();
    char log_buf[192];
    std::snprintf(log_buf,
                  sizeof(log_buf),
                  "[MQTT] disconnected rc=%d reason=%s",
                  rc,
                  MqttRcToString(rc));
    Util::Logger::Info(log_buf);
    status_ = MqttConnectionStatus::kTlsFailed;
    status_reason_ = "connection lost";
  }
  if (!connected) {
    if (now_ms - last_attempt_ms_ >= kReconnectIntervalMs) {
      TryConnect(now_ms);
    }
  }
  last_connected_ = mqtt_client_.connected();
#if defined(DEBUG_MQTT_DIAG)
  if (mqtt_client_.connected()) {
    const uint32_t now_ms = millis();
    if (diag_next_ms_ == 0 || static_cast<int32_t>(now_ms - diag_next_ms_) >= 0) {
      diag_next_ms_ = now_ms + kDiagIntervalMs;
      ++diag_seq_;
      char topic[128];
      if (device_id_ &&
          Services::Topics::BuildDeviceTopic(topic, sizeof(topic), device_id_, "diag")) {
        char payload[96];
        std::snprintf(payload,
                      sizeof(payload),
                      "{\"seq\":%lu}",
                      static_cast<unsigned long>(diag_seq_));
        Publish(topic, payload, false, 0);
      }
    }
  }
#endif
#endif
}

void MqttService::SetWifiReady(bool ready) {
  if (ready == wifi_ready_) {
    UpdateWaitingStatus();
    return;
  }
  wifi_ready_ = ready;
  UpdateWaitingStatus();
#if defined(ARDUINO)
  if (wifi_ready_) {
    Util::Logger::Info("[NET] wifi ready -> start mqtt");
    const uint32_t now_ms = millis();
    if (time_service_) {
      time_service_->RequestSyncNow(now_ms);
    }
    last_attempt_ms_ = 0;
    if (config_ready_ && RouteHasRequiredTime()) {
      TryConnect(now_ms);
    }
  } else {
    Util::Logger::Info("[NET] wifi lost -> stop mqtt");
    wifi_client_.stop();
    last_connected_ = false;
    last_attempt_ms_ = 0;
    last_subscribe_attempt_ms_ = 0;
  }
#else
  Util::Logger::Info(ready ? "[NET] wifi ready -> start mqtt" : "[NET] wifi lost -> stop mqtt");
#endif
}

bool MqttService::RouteHasRequiredTime() const {
  if (route_.UsesLocal()) return true;
#if defined(UNIT_TEST)
  return time_service_ && time_service_->HasValidTime();
#elif defined(ARDUINO)
  const std::time_t now = std::time(nullptr);
  if (now <= 0) {
    return false;
  }
  std::tm utc{};
  gmtime_r(&now, &utc);
  const int year = utc.tm_year + 1900;
  return year >= 2025 && year <= 2040;
#else
  return false;
#endif
}

void MqttService::UpdateWaitingStatus() {
  if (!config_ready_) {
    status_ = MqttConnectionStatus::kNotConfigured;
    return;
  }
  if (!wifi_ready_) {
    status_ = MqttConnectionStatus::kWaitingWifi;
    status_reason_ = "waiting for Wi-Fi";
    return;
  }
  if (!RouteHasRequiredTime()) {
    status_ = MqttConnectionStatus::kWaitingTime;
    status_reason_ = "waiting for valid system time";
    return;
  }
  if (status_ != MqttConnectionStatus::kConnected
      && status_ != MqttConnectionStatus::kAuthFailed
      && status_ != MqttConnectionStatus::kTlsFailed) {
    status_ = MqttConnectionStatus::kConnecting;
    status_reason_ = "ready for TLS connection";
  }
}

#if defined(UNIT_TEST)
void MqttService::SetConnectedForTests(bool connected) {
  if (connected && !connected_) ++connection_generation_;
  connected_ = connected;
  if (connected) {
    status_ = MqttConnectionStatus::kConnected;
    status_reason_ = "connected";
  }
}

void MqttService::SetPublishHook(PublishHook hook) {
  publish_hook_ = hook;
}

void MqttService::InjectMessage(const char* topic, const char* payload) {
  PushEvent(topic, payload);
}

bool MqttService::IsConfiguredForTests() const {
  return config_ready_;
}
#endif

void MqttService::PushEvent(const char* topic, const char* payload) {
  if (!event_queue_ || !topic || !payload) {
    return;
  }

  Core::Event event{};
  event.type = Core::EventType::kMqttMessage;
  event.value = route_generation_;

  std::strncpy(event.mqtt.topic, topic, Core::kMqttTopicMax - 1);
  event.mqtt.topic[Core::kMqttTopicMax - 1] = '\0';
  std::strncpy(event.mqtt.payload, payload, Core::kMqttPayloadMax - 1);
  event.mqtt.payload[Core::kMqttPayloadMax - 1] = '\0';

  event_queue_->Push(event);
}

#if defined(ARDUINO)
bool MqttService::TryConnect(uint32_t now_ms) {
  if (!config_ready_ || !device_id_ || device_id_[0] == '\0') {
    status_ = MqttConnectionStatus::kNotConfigured;
    status_reason_ = "mqtt.json invalid";
    last_attempt_ms_ = now_ms;
    return false;
  }
  if (!wifi_ready_) {
    status_ = MqttConnectionStatus::kWaitingWifi;
    status_reason_ = "waiting for Wi-Fi";
    last_attempt_ms_ = now_ms;
    return false;
  }
  if (!RouteHasRequiredTime()) {
    status_ = MqttConnectionStatus::kWaitingTime;
    status_reason_ = "waiting for valid system time";
    last_attempt_ms_ = now_ms;
    return false;
  }

  const char* client_id = device_id_;

  char log_buf[192];
  std::snprintf(log_buf,
                sizeof(log_buf),
                "[MQTT] connect attempt host=%s port=%u client_id=%s tls=true",
                GetHost(),
                static_cast<unsigned int>(GetPort()),
                client_id);
  Util::Logger::Info(log_buf);

  status_ = MqttConnectionStatus::kConnecting;
  status_reason_ = "TLS connection in progress";
  const bool local = route_.UsesLocal();
  wifi_client_.SelectTrust(local ? profile_.ca : Config::kIsrgRootX1, local);
  // V etoi versii WiFiClientSecure oba znacheniya zadayutsya v sekundah.
  wifi_client_.setTimeout(local ? 2 : 4);
  wifi_client_.setHandshakeTimeout(local ? 3 : 6);
  mqtt_client_.setServer(GetHost(), GetPort());
  const bool connected = mqtt_client_.connect(client_id, device_id_, local ? profile_.password : credential_.password);

  if (connected) {
    ++connection_generation_;
    route_.Connected();
    Util::Logger::Info("[MQTT] connected");
    status_ = MqttConnectionStatus::kConnected;
    status_reason_ = "connected";
    SubscribePending(millis());
  } else {
    wifi_client_.stop();
    if (local) {
      route_.LocalAttemptFailed(cloud_ready_, PumpActive());
      if (route_.IsCloudFallback()) {
        ++route_generation_;
        last_local_probe_ms_ = now_ms;
      }
    }
    const int rc = mqtt_client_.state();
    if (rc == 4 || rc == 5) {
      status_ = MqttConnectionStatus::kAuthFailed;
      status_reason_ = "broker rejected credentials";
    } else {
      status_ = MqttConnectionStatus::kTlsFailed;
      status_reason_ = "TLS connection failed";
    }
    std::snprintf(log_buf,
                  sizeof(log_buf),
                  "[MQTT] connect failed rc=%d reason=%s status=%s",
                  rc,
                  MqttRcToString(rc),
                  GetStatusName());
    Util::Logger::Info(log_buf);
  }

  last_attempt_ms_ = millis();
  last_connected_ = connected;
  return connected;
}

bool MqttService::StorePendingSub(const char* topic, int qos) {
  if (!topic) {
    return false;
  }
  for (size_t i = 0; i < kMaxPendingSubs; ++i) {
    if (pending_subs_[i].used && std::strcmp(pending_subs_[i].topic, topic) == 0) {
      pending_subs_[i].qos = qos;
      return true;
    }
  }
  for (size_t i = 0; i < kMaxPendingSubs; ++i) {
    if (!pending_subs_[i].used) {
      std::strncpy(pending_subs_[i].topic, topic, sizeof(pending_subs_[i].topic) - 1);
      pending_subs_[i].topic[sizeof(pending_subs_[i].topic) - 1] = '\0';
      pending_subs_[i].qos = qos;
      pending_subs_[i].used = true;
      return true;
    }
  }
  Util::Logger::Info("[MQTT] pending_subs full");
  return false;
}

void MqttService::SubscribePending(uint32_t now_ms) {
  last_subscribe_attempt_ms_ = now_ms;
  for (size_t i = 0; i < kMaxPendingSubs; ++i) {
    if (!pending_subs_[i].used) {
      continue;
    }
    const bool ok = mqtt_client_.subscribe(pending_subs_[i].topic, pending_subs_[i].qos);
    char log_buf[192];
    std::snprintf(log_buf,
                  sizeof(log_buf),
                  "[MQTT] subscribe topic=%s qos=%d ok=%s",
                  pending_subs_[i].topic,
                  pending_subs_[i].qos,
                  ok ? "true" : "false");
    Util::Logger::Info(log_buf);
  }
}

void MqttService::OnMessageThunk(char* topic, uint8_t* payload, unsigned int length) {
  if (active_instance_) {
    active_instance_->HandleMessage(topic, payload, length);
  }
}

void MqttService::HandleMessage(char* topic, uint8_t* payload, unsigned int length) {
  if (!payload) {
    return;
  }

  if (length >= Core::kMqttPayloadMax) {
    if (length < LocalBrokerProfile::kMaxDocument && !pending_enrollment_ && cloud_ready_ &&
        profile_.mode == BrokerMode::kCloud && Topics::IsCmdTopic(topic, device_id_) && !PumpActive() &&
        !std::memchr(payload, 0, length)) {
      pending_enrollment_.reset(new char[length + 1]);
      std::memcpy(pending_enrollment_.get(), payload, length);
      pending_enrollment_[length] = 0;
    }
    return;
  }
  char payload_buf[Core::kMqttPayloadMax];
  unsigned int copy_len = length;
  if (copy_len >= Core::kMqttPayloadMax) {
    copy_len = Core::kMqttPayloadMax - 1;
  }
  std::memcpy(payload_buf, payload, copy_len);
  payload_buf[copy_len] = '\0';

  const bool truncated = length >= Core::kMqttPayloadMax;
  const char* topic_str = topic ? topic : "";
  std::string log_line = "[MQTT] rx topic=";
  log_line += topic_str;
  log_line += " bytes=";
  log_line += std::to_string(length);
  if (truncated) {
    log_line += " truncated=true";
  }
  Util::Logger::Info(log_line.c_str());

  PushEvent(topic, payload_buf);
}
#endif

}
