/*
 * Chto v faile: realizaciya web-nastroiki Wi-Fi i zapisi konfiguracii.
 * Rol v arhitekture: services.
 * Naznachenie: logika i vzaimodeistvie komponenta v sloe services.
 * Soderzhit: realizacii metodov i vspomogatelnye funkcii.
 */

#include "services/WebConfigService.h"
#include "services/TimeService.h"
#include "services/PumpDiagnostics.h"
#include "modules/ActuatorModule.h"
#include "modules/OtaModule.h"

#include <cctype>
#include <cstdio>
#include <cstring>

#include "core/EventQueue.h"
#include "services/MqttService.h"
#include "services/StorageService.h"
#include "services/WiFiService.h"
#include "services/website/WebsiteContent.h"
#include "util/JsonUtil.h"
#include "util/Logger.h"

#if defined(ARDUINO)
#include <Arduino.h>
#include <WebServer.h>
#include <WiFi.h>
#if defined(ESP32)
#include <esp_heap_caps.h>
#endif
#endif

namespace Services {

static const char* kWifiConfigPath = "/cfg/wifi.json";
#if defined(ARDUINO)
// Shablon dlya podstanovki statusa Wi-Fi na servere.
static const char kWifiStatusPlaceholder[] = "{{WIFI_STATUS_LINE}}";
// Shablon dlya podstanovki polnogo ID ustrojstva.
static const char kDeviceIdPlaceholder[] = "{{DEVICE_ID_LINE}}";
// Shablon dlya podstanovki statusa MQTT na servere.
static const char kMqttStatusPlaceholder[] = "{{MQTT_STATUS_LINE}}";

// Vozvrashaet russkoe nazvanie statusa MQTT dlya lokalnogo web UI.
static const char* MqttStatusLabel(MqttConnectionStatus status) {
  switch (status) {
    case MqttConnectionStatus::kWaitingWifi:
      return "ожидание Wi-Fi";
    case MqttConnectionStatus::kWaitingTime:
      return "ожидание точного времени";
    case MqttConnectionStatus::kConnecting:
      return "подключение";
    case MqttConnectionStatus::kConnected:
      return "подключено";
    case MqttConnectionStatus::kAuthFailed:
      return "ошибка авторизации";
    case MqttConnectionStatus::kTlsFailed:
      return "ошибка защищённого соединения";
    case MqttConnectionStatus::kNotConfigured:
    default:
      return "не настроено";
  }
}

// Vozvrashaet russkoe opisanie prichiny MQTT dlya lokalnogo web UI.
static const char* MqttReasonLabel(const char* reason) {
  if (!reason || reason[0] == '\0') {
    return "причина не указана";
  }
  if (std::strcmp(reason, "configured") == 0) {
    return "настроено";
  }
  if (std::strcmp(reason, "storage unavailable") == 0) {
    return "хранилище недоступно";
  }
  if (std::strcmp(reason, "mqtt.json missing") == 0) {
    return "файл mqtt.json отсутствует";
  }
  if (std::strcmp(reason, "mqtt.json read failed") == 0) {
    return "не удалось прочитать mqtt.json";
  }
  if (std::strcmp(reason, "mqtt.json invalid") == 0) {
    return "файл mqtt.json повреждён";
  }
  if (std::strcmp(reason, "mqtt.json device_id mismatch") == 0) {
    return "device_id в mqtt.json не совпадает";
  }
  if (std::strcmp(reason, "waiting for Wi-Fi") == 0) {
    return "ожидание Wi-Fi";
  }
  if (std::strcmp(reason, "waiting for valid system time") == 0) {
    return "ожидание точного времени";
  }
  if (std::strcmp(reason, "ready for TLS connection") == 0) {
    return "готово к защищённому соединению";
  }
  if (std::strcmp(reason, "TLS connection in progress") == 0) {
    return "устанавливается защищённое соединение";
  }
  if (std::strcmp(reason, "connected") == 0) {
    return "соединение установлено";
  }
  if (std::strcmp(reason, "connection lost") == 0) {
    return "соединение потеряно";
  }
  if (std::strcmp(reason, "broker rejected credentials") == 0) {
    return "сервер отклонил учётные данные";
  }
  if (std::strcmp(reason, "TLS connection failed") == 0) {
    return "не удалось установить защищённое соединение";
  }
  if (std::strcmp(reason, "OTA HTTPS transport in progress") == 0) {
    return "выполняется обновление прошивки";
  }
  return "неизвестная причина";
}

// Log heap dlya diagnostiki prosadok i fragmentacii pamyati.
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

// Otdaet chast' HTML bez bol'shih vremennyh String.
static void SendContentSpan(WebServer* server, const char* start, size_t len) {
  if (!server || !start || len == 0) {
    return;
  }
  // Razmer kuska dlya bezopasnoy otpravki v WebServer.
  static const size_t kChunkSize = 256;
  char buf[kChunkSize + 1];
  size_t offset = 0;
  while (offset < len) {
    size_t chunk = len - offset;
    if (chunk > kChunkSize) {
      chunk = kChunkSize;
    }
    std::memcpy(buf, start + offset, chunk);
    buf[chunk] = '\0';
    server->sendContent(buf);
    offset += chunk;
  }
}
#endif

static const char* SkipWsLocal(const char* ptr) {
  const char* current = ptr;
  while (current && *current && std::isspace(static_cast<unsigned char>(*current))) {
    ++current;
  }
  return current;
}

static bool ExtractStringField(const char* start,
                               const char* limit,
                               const char* key,
                               char* out,
                               size_t out_size) {
  if (!start || !limit || !key || !out || out_size == 0) {
    return false;
  }
  char pattern[64];
  std::snprintf(pattern, sizeof(pattern), "\"%s\"", key);
  const char* key_pos = std::strstr(start, pattern);
  if (!key_pos || key_pos >= limit) {
    return false;
  }
  const char* colon = std::strchr(key_pos + std::strlen(pattern), ':');
  if (!colon || colon >= limit) {
    return false;
  }
  const char* value = SkipWsLocal(colon + 1);
  if (!value || value >= limit || *value != '"') {
    return false;
  }
  ++value;
  size_t written = 0;
  while (value < limit && *value && *value != '"' && written + 1 < out_size) {
    out[written++] = *value++;
  }
  if (value >= limit || *value != '"') {
    return false;
  }
  out[written] = '\0';
  return true;
}

static bool ExtractStringFieldJson(const char* json, const char* key, char* out, size_t out_size) {
  if (!json) {
    return false;
  }
  return ExtractStringField(json, json + std::strlen(json), key, out, out_size);
}

static void CopyField(const char* src, char* out, size_t out_size) {
  if (!out || out_size == 0) {
    return;
  }
  if (!src) {
    out[0] = '\0';
    return;
  }
  std::strncpy(out, src, out_size - 1);
  out[out_size - 1] = '\0';
}

static bool LoadNetworksFromStorage(StorageService* storage,
                                    WiFiNetworkList& out,
                                    char* json_buf,
                                    size_t json_buf_size) {
  out.count = 0;
  if (!storage) {
    Util::Logger::Info("[WIFI] cfg file missing -> builtin defaults");
    return false;
  }
  if (!storage->Exists(kWifiConfigPath)) {
    Util::Logger::Info("[WIFI] cfg file missing -> builtin defaults");
    return false;
  }
  if (!storage->ReadFile(kWifiConfigPath, json_buf, json_buf_size)) {
    return false;
  }
  return WiFiService::ParseWifiConfig(json_buf, out);
}

enum class BuildJsonResult {
  kOk = 0,
  kTooLarge = 1,
  kInvalid = 2
};

static size_t CountDigits(uint32_t value) {
  size_t digits = 1;
  while (value >= 10) {
    value /= 10;
    ++digits;
  }
  return digits;
}

static bool CanFitNetworksJson(const WiFiNetworkList& list, size_t out_size) {
  const char* json_prefix = "{\"schema_version\":";
  const char* json_mid = ",\"networks\":[";
  const char* json_suffix = "]}";
  const char* entry_prefix = "{\"ssid\":\"";
  const char* entry_mid = "\",\"password\":\"";
  const char* entry_suffix = "\"}";
  size_t needed = std::strlen(json_prefix) + CountDigits(Util::kWifiSchemaVersion) +
                  std::strlen(json_mid) + std::strlen(json_suffix) + 1;
  for (size_t i = 0; i < list.count; ++i) {
    needed += std::strlen(entry_prefix);
    needed += std::strlen(list.entries[i].ssid);
    needed += std::strlen(entry_mid);
    needed += std::strlen(list.entries[i].password);
    needed += std::strlen(entry_suffix);
    if (i + 1 < list.count) {
      needed += 1;
    }
  }
  return needed <= out_size;
}

static BuildJsonResult BuildNetworksJson(const WiFiNetworkList& list, char* out, size_t out_size) {
  if (!CanFitNetworksJson(list, out_size)) {
    return BuildJsonResult::kTooLarge;
  }
  const char* ssids[kWifiMaxNetworks];
  const char* passwords[kWifiMaxNetworks];
  for (size_t i = 0; i < list.count; ++i) {
    ssids[i] = list.entries[i].ssid;
    passwords[i] = list.entries[i].password;
  }
  if (!Util::EncodeWifiConfig(ssids, passwords, list.count, out, out_size)) {
    return BuildJsonResult::kInvalid;
  }
  return BuildJsonResult::kOk;
}

static bool WriteOkEmpty(char* out, size_t out_size) {
  const int written = std::snprintf(out, out_size, "{\"ok\":true,\"networks\":[]}");
  return written > 0 && static_cast<size_t>(written) < out_size;
}

static bool WriteTooLargeError(char* out, size_t out_size) {
  const int written = std::snprintf(out, out_size, "{\"ok\":false,\"error\":\"response_too_large\"}");
  return written > 0 && static_cast<size_t>(written) < out_size;
}

static bool UpsertNetwork(WiFiNetworkList& list, const char* ssid, const char* password) {
  for (size_t i = 0; i < list.count; ++i) {
    if (std::strcmp(list.entries[i].ssid, ssid) == 0) {
      CopyField(password, list.entries[i].password, sizeof(list.entries[i].password));
      return true;
    }
  }
  if (list.count >= kWifiMaxNetworks) {
    return false;
  }
  CopyField(ssid, list.entries[list.count].ssid, sizeof(list.entries[list.count].ssid));
  CopyField(password, list.entries[list.count].password, sizeof(list.entries[list.count].password));
  list.count++;
  return true;
}

static bool RemoveNetwork(WiFiNetworkList& list, const char* ssid) {
  for (size_t i = 0; i < list.count; ++i) {
    if (std::strcmp(list.entries[i].ssid, ssid) == 0) {
      for (size_t j = i + 1; j < list.count; ++j) {
        list.entries[j - 1] = list.entries[j];
      }
      list.count--;
      return true;
    }
  }
  return false;
}

bool WebConfigService::BuildWifiConfigJson(const char* ssid,
                                           const char* password,
                                           char* out,
                                           size_t out_size) {
  const char* ssids[1] = {ssid};
  const char* passwords[1] = {password};
  return Util::EncodeWifiConfig(ssids, passwords, 1, out, out_size);
}

WiFiNetworkList WebConfigService::GetNetworksForDisplay() {
  if (wifi_) {
    return wifi_->GetPreferredNetworks();
  }

  WiFiNetworkList networks{};
  LoadNetworksFromStorage(storage_, networks, wifi_json_buf_, sizeof(wifi_json_buf_));
  return networks;
}

#if defined(UNIT_TEST)
WiFiNetworkList WebConfigService::GetNetworksForTests() {
  return GetNetworksForDisplay();
}
#endif

#if defined(ARDUINO)
bool WebConfigService::OwnerRequest() {
  const String address = WiFi.softAPIP().toString();
  const String host = server_->hostHeader();
  const bool allowed = wifi_ && wifi_->IsOwnerApActive() && server_->client().localIP() == WiFi.softAPIP() &&
      (host == address || host == address + ":80") && server_->header("X-Grovika-Setup") == "1";
  if (!allowed) server_->send(403, "text/plain; charset=utf-8", "Подключитесь к персональной сети устройства с паролем владельца.");
  return allowed;
}

void WebConfigService::HandleOwnerConsole() {
  for (unsigned count = 0; count < 24 && Serial.available() > 0; ++count) {
    int ch = Serial.read();
    if (ch == '\r') continue;
    if (ch == '\n') {
      console_command_[console_length_] = 0;
      if (!std::strcmp(console_command_, "GH OWNER") && wifi_) {
        char key[33]{};
        if (wifi_->OpenOwnerSetup(key)) Serial.printf("Grovika owner Wi-Fi key: %s\n", key);
      } else if (!std::strcmp(console_command_, "GH DIAG") && diagnostics_ && actuator_) {
        char report[1664];
        if (diagnostics_->Report(report, sizeof(report), actuator_->GuardReady(), actuator_->IsPumpRunning(),
                                 actuator_->PumpPinActive(), ota_ && ota_->BlocksPump()))
          Serial.println(report);
      }
      console_length_ = 0;
    } else if (console_length_ + 1 < sizeof(console_command_)) {
      console_command_[console_length_++] = static_cast<char>(ch);
    }
  }
}
#endif

void WebConfigService::Init(Core::Context& ctx) {
  storage_ = ctx.storage;
  diagnostics_ = ctx.pump_diagnostics;
  actuator_ = ctx.actuator;
  ota_ = ctx.ota;
  wifi_ = ctx.wifi;
  event_queue_ = ctx.event_queue;
  device_id_ = ctx.device_id;
  mqtt_ = ctx.mqtt;
  time_ = ctx.time;
  Util::Logger::Info("[CFG] init WebConfigService");

#if defined(ARDUINO)
  if (!server_) {
    server_ = new WebServer(80);
  }
  const char* setup_headers[] = {"X-Grovika-Setup"};
  server_->collectHeaders(setup_headers, 1);
  server_->on("/api/broker/profile", HTTP_POST, [this]() {
    if (!OwnerRequest()) return;
    const String raw = server_->arg("plain");
    if (raw.length() >= LocalBrokerProfile::kMaxDocument || !mqtt_ || !mqtt_->SaveLocalProfile(raw.c_str())) {
      server_->send(409, "text/plain; charset=utf-8", "Проверьте профиль и номер устройства. Во время полива смена сервера недоступна.");
      return;
    }
    server_->send(200, "text/plain; charset=utf-8", "Локальный профиль сохранён.");
  });
  server_->on("/api/broker/mode", HTTP_POST, [this]() {
    if (!OwnerRequest()) return;
    const BrokerMode mode = LocalBrokerProfile::ParseMode(server_->arg("plain").c_str());
    if (!mqtt_ || !mqtt_->SelectBrokerMode(mode)) {
      server_->send(409, "text/plain; charset=utf-8", "Переход недоступен. Проверьте привязку и дождитесь остановки насоса.");
      return;
    }
    server_->send(200, "text/plain; charset=utf-8", mode == BrokerMode::kCloud ?
        "Выбран облачный MQTT. Восстановление сценариев фермы доступно в кабинете GrowerHub." : "Режим сохранён.");
  });

  server_->on("/", HTTP_GET, [this]() {
    LogHeap("web_before_render");
    const bool sta_connected = WiFi.status() == WL_CONNECTED;
    String ip;
    if (sta_connected) {
      ip = WiFi.localIP().toString();
    }
    String wifi_line = "Wi-Fi: ";
    wifi_line += sta_connected ? "подключено" : "нет подключения";
    wifi_line += " (IP=";
    if (sta_connected) {
      wifi_line += ip;
    } else {
      wifi_line += "-";
    }
    wifi_line += ")";

    String device_line = "ID устройства: ";
    device_line += device_id_ ? device_id_ : "неизвестно";
    String mqtt_line = "MQTT: ";
    mqtt_line += mqtt_ ? MqttStatusLabel(mqtt_->GetStatus()) : "не настроено";
    mqtt_line += " (сервер=";
    mqtt_line += mqtt_ ? mqtt_->GetHost() : "growerhub.ru";
    mqtt_line += " порт=";
    mqtt_line += mqtt_ ? String(mqtt_->GetPort()) : String(8883);
    mqtt_line += " TLS=включён причина=";
    mqtt_line += mqtt_ ? MqttReasonLabel(mqtt_->GetStatusReason()) : "сервис MQTT недоступен";
    mqtt_line += ")";
    if (mqtt_) {
      mqtt_line += " · ";
      switch (mqtt_->GetBrokerMode()) {
        case BrokerMode::kAutonomous: mqtt_line += "автономная работа"; break;
        case BrokerMode::kReliable: mqtt_line += "повышение надёжности"; break;
        case BrokerMode::kCloud: mqtt_line += "облачное управление"; break;
        default: mqtt_line += "требуется восстановить профиль";
      }
    }

    const char* html = Website::Html();
    const char* device_pos = std::strstr(html, kDeviceIdPlaceholder);
    if (!device_pos) {
      server_->send(200, "text/html", html);
      LogHeap("web_after_send");
      return;
    }
    const char* after_device = device_pos + std::strlen(kDeviceIdPlaceholder);
    const char* wifi_pos = std::strstr(after_device, kWifiStatusPlaceholder);
    if (!wifi_pos) {
      server_->send(200, "text/html", html);
      LogHeap("web_after_send");
      return;
    }
    const char* after_wifi = wifi_pos + std::strlen(kWifiStatusPlaceholder);
    const char* mqtt_pos = std::strstr(after_wifi, kMqttStatusPlaceholder);
    if (!mqtt_pos) {
      server_->send(200, "text/html", html);
      LogHeap("web_after_send");
      return;
    }
    const char* after_mqtt = mqtt_pos + std::strlen(kMqttStatusPlaceholder);

    server_->setContentLength(CONTENT_LENGTH_UNKNOWN);
    server_->send(200, "text/html", "");
    SendContentSpan(server_, html, static_cast<size_t>(device_pos - html));
    server_->sendContent(device_line);
    SendContentSpan(server_, after_device, static_cast<size_t>(wifi_pos - after_device));
    server_->sendContent(wifi_line);
    SendContentSpan(server_, after_wifi, static_cast<size_t>(mqtt_pos - after_wifi));
    server_->sendContent(mqtt_line);
    SendContentSpan(server_, after_mqtt, std::strlen(after_mqtt));
    LogHeap("web_after_send");
  });

  server_->on("/style.css", HTTP_GET, [this]() {
    server_->send(200, "text/css", Website::Css());
  });

  server_->on("/app.js", HTTP_GET, [this]() {
    server_->send(200, "application/javascript", Website::Js());
  });

  server_->on("/api/networks", HTTP_GET, [this]() {
    wifi_list_ = GetNetworksForDisplay();
    if (wifi_list_.count > 0) {
      const BuildJsonResult result = BuildNetworksJson(wifi_list_, wifi_json_buf_, sizeof(wifi_json_buf_));
      if (result == BuildJsonResult::kTooLarge) {
        if (WriteTooLargeError(wifi_json_buf_, sizeof(wifi_json_buf_))) {
          server_->send(500, "application/json", wifi_json_buf_);
        } else {
          server_->send(500, "text/plain", "response_too_large");
        }
        return;
      }
      if (result != BuildJsonResult::kOk) {
        if (WriteOkEmpty(wifi_json_buf_, sizeof(wifi_json_buf_))) {
          server_->send(200, "application/json", wifi_json_buf_);
        } else {
          server_->send(200, "application/json", "{\"ok\":true,\"networks\":[]}");
        }
        return;
      }
      server_->send(200, "application/json", wifi_json_buf_);
      return;
    }
    if (WriteOkEmpty(wifi_json_buf_, sizeof(wifi_json_buf_))) {
      server_->send(200, "application/json", wifi_json_buf_);
    } else {
      server_->send(200, "application/json", "{\"ok\":true,\"networks\":[]}");
    }
  });

  server_->on("/api/networks", HTTP_POST, [this]() {
    if (!storage_) {
      server_->send(500, "text/plain", "Хранилище недоступно");
      return;
    }
    const String body = server_->arg("plain");
    char ssid[kWifiSsidMaxLen + 1];
    char password[kWifiPasswordMaxLen + 1];
    if (!ExtractStringFieldJson(body.c_str(), "ssid", ssid, sizeof(ssid))) {
      server_->send(400, "text/plain", "Укажите имя сети");
      return;
    }
    if (!ExtractStringFieldJson(body.c_str(), "password", password, sizeof(password))) {
      password[0] = '\0';
    }

    wifi_list_ = GetNetworksForDisplay();
    if (!UpsertNetwork(wifi_list_, ssid, password)) {
      server_->send(400, "text/plain", "Достигнут лимит сохранённых сетей");
      return;
    }

    const BuildJsonResult result = BuildNetworksJson(wifi_list_, wifi_json_buf_, sizeof(wifi_json_buf_));
    if (result == BuildJsonResult::kTooLarge) {
      if (WriteTooLargeError(wifi_json_buf_, sizeof(wifi_json_buf_))) {
        server_->send(500, "application/json", wifi_json_buf_);
      } else {
        server_->send(500, "text/plain", "response_too_large");
      }
      return;
    }
    if (result != BuildJsonResult::kOk) {
      server_->send(400, "text/plain", "Некорректные данные");
      return;
    }
    if (!storage_->WriteFileAtomic(kWifiConfigPath, wifi_json_buf_)) {
      server_->send(500, "text/plain", "Не удалось сохранить сеть");
      return;
    }
    char log_buf[160];
    std::snprintf(log_buf,
                  sizeof(log_buf),
                  "[CFG] wifi.json saved ssid=%s",
                  ssid);
    Util::Logger::Info(log_buf);
    if (event_queue_) {
      Core::Event event{};
      event.type = Core::EventType::kWifiConfigUpdated;
      event_queue_->Push(event);
    }
    server_->send(200, "application/json", wifi_json_buf_);
  });

  server_->on("/api/networks", HTTP_DELETE, [this]() {
    if (!storage_) {
      server_->send(500, "text/plain", "Хранилище недоступно");
      return;
    }
    const String ssid = server_->arg("ssid");
    if (ssid.length() == 0) {
      server_->send(400, "text/plain", "Укажите имя сети");
      return;
    }
    wifi_list_ = GetNetworksForDisplay();
    if (wifi_list_.count == 0) {
      server_->send(404, "text/plain", "Сеть не найдена");
      return;
    }
    if (!RemoveNetwork(wifi_list_, ssid.c_str())) {
      server_->send(404, "text/plain", "Сеть не найдена");
      return;
    }
    if (wifi_list_.count == 0) {
      server_->send(400, "text/plain", "Нельзя удалить последнюю сеть");
      return;
    }
    const BuildJsonResult result = BuildNetworksJson(wifi_list_, wifi_json_buf_, sizeof(wifi_json_buf_));
    if (result == BuildJsonResult::kTooLarge) {
      if (WriteTooLargeError(wifi_json_buf_, sizeof(wifi_json_buf_))) {
        server_->send(500, "application/json", wifi_json_buf_);
      } else {
        server_->send(500, "text/plain", "response_too_large");
      }
      return;
    }
    if (result != BuildJsonResult::kOk) {
      server_->send(400, "text/plain", "Некорректные данные");
      return;
    }
    if (!storage_->WriteFileAtomic(kWifiConfigPath, wifi_json_buf_)) {
      server_->send(500, "text/plain", "Не удалось сохранить сеть");
      return;
    }
    if (event_queue_) {
      Core::Event event{};
      event.type = Core::EventType::kWifiConfigUpdated;
      event_queue_->Push(event);
    }
    server_->send(200, "application/json", wifi_json_buf_);
  });

  server_->on("/diagnostics", HTTP_GET, [this]() {
    char report[1664];
    server_->sendHeader("Cache-Control", "no-store");
    if (diagnostics_ && actuator_ &&
        diagnostics_->Report(report, sizeof(report), actuator_->GuardReady(), actuator_->IsPumpRunning(),
                             actuator_->PumpPinActive(), ota_ && ota_->BlocksPump()))
      server_->send(200, "application/json", report);
    else
      server_->send(503, "application/json", "{}");
  });

  server_->on("/status", HTTP_GET, [this]() {
    char payload[512];
    const bool sta_connected = WiFi.status() == WL_CONNECTED;
    const bool ap_active = (WiFi.getMode() & WIFI_AP) != 0;
    String sta_ip = WiFi.localIP().toString();
    String ap_ip = WiFi.softAPIP().toString();
    String active_ap_ssid = ap_active ? WiFi.softAPSSID() : String();
    const char* device_id = device_id_ ? device_id_ : "GROVIKA_UNKNOWN";
    std::snprintf(payload,
                  sizeof(payload),
                  "{\"device_id\":\"%s\",\"sta_connected\":%s,\"sta_ip\":\"%s\","
                  "\"clock_valid\":%s,\"uptime_s\":%lu,\"ap_active\":%s,\"ap_ssid\":\"%s\",\"ap_ip\":\"%s\","
                  "\"ap_stations\":%u,\"wifi_channel\":%d,\"mqtt\":{\"status\":\"%s\","
                  "\"reason\":\"%s\",\"host\":\"%s\",\"port\":%u,\"tls\":true}}",
                  device_id,
                  sta_connected ? "true" : "false",
                  sta_ip.c_str(),
                  time_ && time_->HasValidTime() ? "true" : "false",
                  static_cast<unsigned long>(millis() / 1000),
                  ap_active ? "true" : "false",
                  active_ap_ssid.c_str(),
                  ap_ip.c_str(),
                  static_cast<unsigned int>(WiFi.softAPgetStationNum()),
                  WiFi.channel(),
                  mqtt_ ? mqtt_->GetStatusName() : "NOT_CONFIGURED",
                  mqtt_ ? mqtt_->GetStatusReason() : "mqtt service unavailable",
                  mqtt_ ? mqtt_->GetHost() : "growerhub.ru",
                  static_cast<unsigned int>(mqtt_ ? mqtt_->GetPort() : 8883));
    server_->send(200, "application/json", payload);
  });

  server_->begin();
  server_started_ = true;
#endif
}

void WebConfigService::Loop(Core::Context& ctx) {
  (void)ctx;
#if defined(ARDUINO)
  HandleOwnerConsole();
  if (server_started_ && server_) {
    server_->handleClient();
  }
#endif
}

}
