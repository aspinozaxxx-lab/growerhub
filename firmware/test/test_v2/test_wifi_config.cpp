#include <cstdio>
#include <cstring>
#include <unity.h>

#include "core/Context.h"
#include "services/StorageService.h"
#include "services/WiFiService.h"
#include "services/WebConfigService.h"
#include "services/website/WebsiteContent.h"
#include "util/JsonUtil.h"

static void CleanupWifiConfigStorage() {
  std::remove("test/tmp/test_storage_wifi_config/cfg/wifi.json");
  std::remove("test/tmp/test_storage_wifi_config/cfg");
  std::remove("test/tmp/test_storage_wifi_config");
}

void test_wifi_config_codec_storage() {
  CleanupWifiConfigStorage();

  Core::Context ctx{};
  Services::StorageService storage;
  ctx.storage = &storage;

  storage.SetRootForTests("test/tmp/test_storage_wifi_config");
  storage.Init(ctx);

  const char* ssids[] = {"HomeWiFi", "OfficeWiFi"};
  const char* passwords[] = {"homepass", "officepass"};
  char json[512];
  TEST_ASSERT_TRUE(Util::EncodeWifiConfig(ssids, passwords, 2, json, sizeof(json)));
  TEST_ASSERT_TRUE(storage.WriteFileAtomic("/cfg/wifi.json", json));

  char stored[512];
  TEST_ASSERT_TRUE(storage.ReadFile("/cfg/wifi.json", stored, sizeof(stored)));
  TEST_ASSERT_EQUAL_STRING(json, stored);
  TEST_ASSERT_TRUE(Util::ValidateWifiConfig(stored));

  // Novaya zagruzka s tem zhe razdelom nastroek i drugoi setyu v pamyati ESP32.
  Core::Context boot{};
  Services::StorageService mounted;
  Services::WiFiService wifi;
  boot.storage = &mounted;
  mounted.SetRootForTests("test/tmp/test_storage_wifi_config");
  mounted.Init(boot);
  wifi.Init(boot);
  wifi.SetStationForTests("OldExample", "fixture-key");
  const auto saved = wifi.GetPreferredNetworks();
  TEST_ASSERT_EQUAL_UINT(2, saved.count);
  for (size_t i = 0; i < saved.count; ++i) {
    TEST_ASSERT_EQUAL_STRING(ssids[i], saved.entries[i].ssid);
    TEST_ASSERT_EQUAL_STRING(passwords[i], saved.entries[i].password);
  }
}

void test_wifi_config_codec_invalid() {
  const char* bad_json = "{\"schema_version\":3,\"networks\":[{\"ssid\":\"\"}]}";
  TEST_ASSERT_FALSE(Util::ValidateWifiConfig(bad_json));
  const char* empty_json = "{\"schema_version\":2,\"networks\":[{\"ssid\":\"\"}]}";
  TEST_ASSERT_FALSE(Util::ValidateWifiConfig(empty_json));
  const char* valid_json = "{\"schema_version\":2,\"networks\":[{\"ssid\":\"\"},{\"ssid\":\"Ok\"}]}";
  TEST_ASSERT_TRUE(Util::ValidateWifiConfig(valid_json));
  const char* legacy_json = "{\"schema_version\":1,\"networks\":[{\"ssid\":\"Legacy\"}]}";
  TEST_ASSERT_TRUE(Util::ValidateWifiConfig(legacy_json));
  char json[64];
  TEST_ASSERT_FALSE(Util::EncodeWifiConfig("", "pass", json, sizeof(json)));
}

void test_wifi_config_encode_decode_list() {
  const char* ssids[] = {"Net1", "Net2", "Net3"};
  const char* passwords[] = {"pass1", "pass2", "pass3"};
  char json[512];
  TEST_ASSERT_TRUE(Util::EncodeWifiConfig(ssids, passwords, 3, json, sizeof(json)));

  Services::WiFiNetworkList list{};
  TEST_ASSERT_TRUE(Services::WiFiService::ParseWifiConfig(json, list));
  TEST_ASSERT_EQUAL_UINT(3, static_cast<unsigned int>(list.count));
  TEST_ASSERT_EQUAL_STRING("Net1", list.entries[0].ssid);
  TEST_ASSERT_EQUAL_STRING("pass1", list.entries[0].password);
  TEST_ASSERT_EQUAL_STRING("Net2", list.entries[1].ssid);
  TEST_ASSERT_EQUAL_STRING("pass2", list.entries[1].password);
  TEST_ASSERT_EQUAL_STRING("Net3", list.entries[2].ssid);
  TEST_ASSERT_EQUAL_STRING("pass3", list.entries[2].password);
}

void test_wifi_config_max_networks_fit_buffer() {
  const char* ssids[Services::kWifiMaxNetworks];
  const char* passwords[Services::kWifiMaxNetworks];
  for (size_t i = 0; i < Services::kWifiMaxNetworks; ++i) {
    ssids[i] = "12345678901234567890123456789012";
    passwords[i] = "1234567890123456789012345678901234567890123456789012345678901234";
  }
  char json[2048];
  TEST_ASSERT_TRUE(Util::EncodeWifiConfig(
      ssids,
      passwords,
      Services::kWifiMaxNetworks,
      json,
      sizeof(json)));
  TEST_ASSERT_TRUE(Util::ValidateWifiConfig(json));
}

void test_webconfig_build_json() {
  char json[256];
  TEST_ASSERT_TRUE(Services::WebConfigService::BuildWifiConfigJson("Net", "secret", json, sizeof(json)));
  TEST_ASSERT_EQUAL_STRING(
      "{\"schema_version\":2,\"networks\":[{\"ssid\":\"Net\",\"password\":\"secret\"}]}",
      json);
}

void test_webconfig_empty_on_first_boot() {
  CleanupWifiConfigStorage();

  Core::Context ctx{};
  Services::StorageService storage;
  Services::WiFiService wifi;
  Services::WebConfigService web_config;
  ctx.storage = &storage;
  ctx.wifi = &wifi;

  storage.SetRootForTests("test/tmp/test_storage_wifi_config");
  storage.Init(ctx);
  wifi.Init(ctx);
  web_config.Init(ctx);

  const Services::WiFiNetworkList networks = web_config.GetNetworksForTests();
  TEST_ASSERT_EQUAL_UINT(0, static_cast<unsigned int>(networks.count));
  char out[96]{};
  TEST_ASSERT_TRUE(Services::WebConfigService::BuildNetworkNamesJson(networks, out, sizeof(out)));
  TEST_ASSERT_NOT_NULL(std::strstr(out, "\"networks\":[]"));
}

void test_webconfig_networks_never_return_credentials() {
  CleanupWifiConfigStorage();

  Core::Context ctx{};
  Services::StorageService storage;
  Services::WiFiService wifi;
  Services::WebConfigService web_config;
  ctx.storage = &storage;
  ctx.wifi = &wifi;

  storage.SetRootForTests("test/tmp/test_storage_wifi_config");
  storage.Init(ctx);
  TEST_ASSERT_TRUE(storage.WriteFileAtomic(
      "/cfg/wifi.json",
      "{\"schema_version\":1,\"networks\":[{\"ssid\":\"ManualWiFi\",\"password\":\"manualpass\"}]}"));
  wifi.Init(ctx);
  web_config.Init(ctx);

  wifi.SetStationForTests("StoredExample", "fixture-key");
  const Services::WiFiNetworkList networks = web_config.GetNetworksForTests();
  TEST_ASSERT_EQUAL_UINT(2, static_cast<unsigned int>(networks.count));
  TEST_ASSERT_EQUAL_STRING("ManualWiFi", networks.entries[0].ssid);
  TEST_ASSERT_EQUAL_STRING("StoredExample", networks.entries[1].ssid);
  char out[2048]{};
  TEST_ASSERT_TRUE(Services::WebConfigService::BuildNetworkNamesJson(networks, out, sizeof(out)));
  TEST_ASSERT_NOT_NULL(std::strstr(out, "ManualWiFi"));
  TEST_ASSERT_NOT_NULL(std::strstr(out, "StoredExample"));
  TEST_ASSERT_NULL(std::strstr(out, "password"));
  TEST_ASSERT_NULL(std::strstr(out, "fixture-key"));
  TEST_ASSERT_NULL(std::strstr(out, "manualpass"));
  TEST_ASSERT_FALSE(Services::WebConfigService::BuildNetworkNamesJson(networks, out, 8));
}

void test_webconfig_content_is_russian() {
  const char* html = Services::Website::Html();
  const char* js = Services::Website::Js();

  TEST_ASSERT_NOT_NULL(std::strstr(html, "Настройка Wi-Fi"));
  TEST_ASSERT_NOT_NULL(std::strstr(html, "Состояние"));
  TEST_ASSERT_NOT_NULL(std::strstr(html, "id=\"wifi-status\""));
  TEST_ASSERT_NOT_NULL(std::strstr(js, "wifiEl.textContent = s.sta_connected"));
  TEST_ASSERT_NOT_NULL(std::strstr(js, "s.sta_ssid"));
  TEST_ASSERT_NULL(std::strstr(js, "s.ap_ssid"));
  TEST_ASSERT_NOT_NULL(std::strstr(html, "Пароль сети"));
  TEST_ASSERT_NOT_NULL(std::strstr(html, "Сохранённые сети"));
  TEST_ASSERT_NOT_NULL(std::strstr(js, "Сохранённых сетей нет"));
  TEST_ASSERT_NOT_NULL(std::strstr(js, "Удалить"));
  TEST_ASSERT_NULL(std::strstr(js, "net.password"));
  TEST_ASSERT_NOT_NULL(std::strstr(html, "type=\"password\""));
  TEST_ASSERT_NULL(std::strstr(html, "Wi-Fi setup"));
  TEST_ASSERT_NULL(std::strstr(js, "No networks"));
}
