#include <cstdio>
#include <cstring>
#include <unity.h>

#include "core/Context.h"
#include "services/StorageService.h"
#include "services/WiFiService.h"

static void CleanupWifiStorage() {
  std::remove("test/tmp/test_storage_wifi/cfg/wifi.json");
  std::remove("test/tmp/test_storage_wifi/cfg");
  std::remove("test/tmp/test_storage_wifi");
}

void test_wifi_no_shared_defaults() {
  CleanupWifiStorage();

  Core::Context ctx{};
  Services::StorageService storage;
  Services::WiFiService wifi;
  ctx.storage = &storage;

  storage.SetRootForTests("test/tmp/test_storage_wifi");
  storage.Init(ctx);
  wifi.Init(ctx);

  Services::WiFiNetworkList networks = wifi.GetPreferredNetworks();
  TEST_ASSERT_EQUAL_UINT(0, static_cast<unsigned int>(networks.count));
  wifi.SetStationForTests("StoredExample", "fake-preexisting-key");
  networks = wifi.GetPreferredNetworks();
  TEST_ASSERT_EQUAL_UINT(1, static_cast<unsigned int>(networks.count));
  TEST_ASSERT_EQUAL_STRING("StoredExample", networks.entries[0].ssid);
  TEST_ASSERT_EQUAL_STRING("fake-preexisting-key", networks.entries[0].password);
}

void test_wifi_defaults_merge_legacy_user_config() {
  CleanupWifiStorage();

  Core::Context ctx{};
  Services::StorageService storage;
  Services::WiFiService wifi;
  ctx.storage = &storage;

  storage.SetRootForTests("test/tmp/test_storage_wifi");
  storage.Init(ctx);

  const char* payload =
      "{\"schema_version\":1,\"networks\":[{\"ssid\":\"HomeWiFi\",\"password\":\"homepass\"},{\"ssid\":\"OfficeWiFi\",\"password\":\"officepass\"},{\"ssid\":\"StoredExample\",\"password\":\"replacement\"}]}";
  TEST_ASSERT_TRUE(storage.WriteFileAtomic("/cfg/wifi.json", payload));

  wifi.Init(ctx);

  wifi.SetStationForTests("StoredExample", "stale-example");
  Services::WiFiNetworkList networks = wifi.GetPreferredNetworks();
  TEST_ASSERT_EQUAL_UINT(3, static_cast<unsigned int>(networks.count));
  TEST_ASSERT_EQUAL_STRING("HomeWiFi", networks.entries[0].ssid);
  TEST_ASSERT_EQUAL_STRING("homepass", networks.entries[0].password);
  TEST_ASSERT_EQUAL_STRING("OfficeWiFi", networks.entries[1].ssid);
  TEST_ASSERT_EQUAL_STRING("officepass", networks.entries[1].password);
  TEST_ASSERT_EQUAL_STRING("StoredExample", networks.entries[2].ssid);
  TEST_ASSERT_EQUAL_STRING("replacement", networks.entries[2].password);
  wifi.SetStationForTests("BackupExample", "fixture-key");
  networks = wifi.GetPreferredNetworks();
  TEST_ASSERT_EQUAL_UINT(4, static_cast<unsigned int>(networks.count));
  TEST_ASSERT_EQUAL_STRING("BackupExample", networks.entries[3].ssid);
}

void test_wifi_explicit_config_ignores_saved_station() {
  CleanupWifiStorage();

  Core::Context ctx{};
  Services::StorageService storage;
  Services::WiFiService wifi;
  ctx.storage = &storage;

  storage.SetRootForTests("test/tmp/test_storage_wifi");
  storage.Init(ctx);

  const char* payload =
      "{\"schema_version\":2,\"networks\":[{\"ssid\":\"HomeWiFi\",\"password\":\"homepass\"}]}";
  TEST_ASSERT_TRUE(storage.WriteFileAtomic("/cfg/wifi.json", payload));

  wifi.Init(ctx);

  wifi.SetStationForTests("OldExample", "fixture-key");
  Services::WiFiNetworkList networks = wifi.GetPreferredNetworks();
  TEST_ASSERT_EQUAL_UINT(1, static_cast<unsigned int>(networks.count));
  TEST_ASSERT_EQUAL_STRING("HomeWiFi", networks.entries[0].ssid);
  TEST_ASSERT_EQUAL_STRING("homepass", networks.entries[0].password);
}
