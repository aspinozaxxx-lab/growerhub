#include <cstdio>
#include <cstring>
#include <unity.h>

#include "core/Context.h"
#include "services/MqttCredentialConfig.h"
#include "services/MqttService.h"
#include "services/StorageService.h"
#include "services/TimeService.h"
#include "services/Topics.h"
#include "util/Logger.h"

namespace {
const char* kRoot = "test/tmp/test_storage_mqtt_credentials";
const char* kDeviceId = "GROVIKA_040AB1";
const char* kPassword = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";

void CleanupMqttStorage() {
  std::remove("test/tmp/test_storage_mqtt_credentials/cfg/broker.json");
  std::remove("test/tmp/test_storage_mqtt_credentials/cfg/broker-managed");
  std::remove("test/tmp/test_storage_mqtt_credentials/cfg/mqtt.json");
  std::remove("test/tmp/test_storage_mqtt_credentials/cfg");
  std::remove("test/tmp/test_storage_mqtt_credentials");
}

Core::Context BuildContext(Services::StorageService* storage,
                           Services::TimeService* time_service,
                           Services::MqttService* mqtt) {
  Core::Context ctx{};
  ctx.storage = storage;
  ctx.time = time_service;
  ctx.mqtt = mqtt;
  ctx.device_id = kDeviceId;
  return ctx;
}
}

void test_mqtt_config_missing_and_invalid() {
  CleanupMqttStorage();
  Services::StorageService storage;
  Services::TimeService time_service;
  Services::MqttService missing_mqtt;
  Core::Context ctx = BuildContext(&storage, &time_service, &missing_mqtt);
  storage.SetRootForTests(kRoot);
  storage.Init(ctx);

  missing_mqtt.Init(ctx);
  TEST_ASSERT_FALSE(missing_mqtt.IsConfiguredForTests());
  TEST_ASSERT_EQUAL_STRING("NOT_CONFIGURED", missing_mqtt.GetStatusName());
  TEST_ASSERT_EQUAL_STRING("mqtt.json missing", missing_mqtt.GetStatusReason());

  TEST_ASSERT_TRUE(storage.WriteFileAtomic(
      "/cfg/mqtt.json",
      "{\"schema_version\":1,\"device_id\":\"GROVIKA_040AB1\",\"password\":\"short\"}"));
  Services::MqttService invalid_mqtt;
  ctx.mqtt = &invalid_mqtt;
  invalid_mqtt.Init(ctx);
  TEST_ASSERT_FALSE(invalid_mqtt.IsConfiguredForTests());
  TEST_ASSERT_EQUAL_STRING("mqtt.json invalid", invalid_mqtt.GetStatusReason());
}

void test_local_profile_can_be_parked_for_cloud_control() {
  CleanupMqttStorage();
  Services::StorageService storage;
  Services::TimeService time_service;
  Services::MqttService mqtt;
  Core::Context ctx = BuildContext(&storage, &time_service, &mqtt);
  storage.SetRootForTests(kRoot);
  storage.Init(ctx);
  const char* device = kDeviceId;
  const char* raw = R"({"v":1,"device_id":"GROVIKA_040AB1","mode":"reliability","revision":12,
    "host":"192.168.10.3","port":8883,"password":"0123456789012345678901234567890123456789012",
    "ca":"-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----\n"})";
  TEST_ASSERT_TRUE(Services::LocalBrokerProfile::Save(&storage, raw, device));
  TEST_ASSERT_TRUE(Services::LocalBrokerProfile::ChangeMode(&storage, device, Services::BrokerMode::kCloud, 13, true));
  Services::LocalBrokerProfile profile;
  profile.Load(&storage, device);
  TEST_ASSERT_EQUAL(static_cast<int>(Services::BrokerMode::kCloud), static_cast<int>(profile.mode));
  TEST_ASSERT_EQUAL_STRING("192.168.10.3", profile.host);
  Services::BrokerSelection route;
  route.SetMode(profile.mode);
  TEST_ASSERT_FALSE(route.UsesLocal());
  TEST_ASSERT_FALSE(route.IsCloudFallback());
  TEST_ASSERT_TRUE(Services::LocalBrokerProfile::ChangeMode(&storage, device, Services::BrokerMode::kReliable, 14));
  profile.Load(&storage, device);
  TEST_ASSERT_EQUAL(static_cast<int>(Services::BrokerMode::kReliable), static_cast<int>(profile.mode));
  TEST_ASSERT_EQUAL_UINT32(14, profile.policy_revision);
  TEST_ASSERT_EQUAL_STRING("192.168.10.3", profile.host);
  CleanupMqttStorage();
}

void test_local_broker_separates_autonomy_fallback_and_manual_recovery() {
  using Services::BrokerMode;
  const char* envelope = R"({"type":"broker.enroll","device_id":"GROVIKA_040AB1","issued_at":1000})";
  TEST_ASSERT_TRUE(Services::LocalBrokerProfile::IsFreshEnrollment(envelope, "GROVIKA_040AB1", 1100, 999));
  TEST_ASSERT_FALSE(Services::LocalBrokerProfile::IsFreshEnrollment(envelope, "GROVIKA_040AB1", 1121, 0));
  TEST_ASSERT_FALSE(Services::LocalBrokerProfile::IsFreshEnrollment(envelope, "GROVIKA_040AB1", 1100, 1000));
  TEST_ASSERT_FALSE(Services::LocalBrokerProfile::IsFreshEnrollment(envelope, "GROVIKA_040AB2", 1100, 0));
  CleanupMqttStorage();
  Services::StorageService storage;
  Services::TimeService time;
  Services::MqttService device;
  Core::Context ctx = BuildContext(&storage, &time, &device);
  storage.SetRootForTests(kRoot);
  storage.Init(ctx);
  TEST_ASSERT_TRUE(storage.WriteFileAtomic("/cfg/mqtt.json",
      "{\"schema_version\":1,\"device_id\":\"GROVIKA_040AB1\",\"password\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}"));
  device.Init(ctx);
  const char* profile = "{\"v\":1,\"device_id\":\"GROVIKA_040AB1\",\"host\":\"192.168.0.81\",\"port\":8883,"
      "\"mode\":\"autonomous\",\"password\":\"BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB\","
      "\"ca\":\"-----BEGIN CERTIFICATE-----\\nZml4dHVyZQ==\\n-----END CERTIFICATE-----\\n\"}";
  TEST_ASSERT_TRUE(device.SaveLocalProfile(profile));
  Services::MqttService restarted;
  restarted.Init(ctx);
  TEST_ASSERT_EQUAL_STRING("192.168.0.81", restarted.GetHost());
  restarted.SetWifiReady(true);
  TEST_ASSERT_EQUAL_STRING("CONNECTING", restarted.GetStatusName());
  Services::BrokerSelection selection;
  selection.SetMode(restarted.GetBrokerMode());
  for (int i = 0; i < 10; ++i) selection.LocalAttemptFailed(true);
  TEST_ASSERT_TRUE(selection.UsesLocal());
  TEST_ASSERT_FALSE(selection.IsCloudFallback());
  TEST_ASSERT_TRUE(restarted.SelectBrokerMode(BrokerMode::kReliable));
  restarted.SetWifiReady(true);
  TEST_ASSERT_EQUAL_STRING("CONNECTING", restarted.GetStatusName());
  selection.SetMode(restarted.GetBrokerMode());
  for (int i = 0; i < 10; ++i) selection.LocalAttemptFailed(true, true);
  TEST_ASSERT_TRUE(selection.UsesLocal());
  for (int i = 0; i < 3; ++i) selection.LocalAttemptFailed(true);
  TEST_ASSERT_TRUE(selection.IsCloudFallback());
  selection.PreferLocal();
  TEST_ASSERT_TRUE(selection.UsesLocal());
  TEST_ASSERT_TRUE(storage.WriteFileAtomic("/cfg/broker.json", "{"));
  restarted.Init(ctx);
  TEST_ASSERT_FALSE(restarted.IsConfiguredForTests());
  TEST_ASSERT_TRUE(restarted.SelectBrokerMode(BrokerMode::kCloud));
  restarted.Init(ctx);
  TEST_ASSERT_TRUE(restarted.IsConfiguredForTests());
  TEST_ASSERT_EQUAL_STRING("growerhub.ru", restarted.GetHost());
  restarted.SetWifiReady(true);
  TEST_ASSERT_EQUAL_STRING("WAITING_TIME", restarted.GetStatusName());
  CleanupMqttStorage();
}

void test_mqtt_config_tls_time_gate_and_secret_free_log() {
  CleanupMqttStorage();
  Services::StorageService storage;
  Services::TimeService time_service;
  Services::MqttService mqtt;
  Core::Context ctx = BuildContext(&storage, &time_service, &mqtt);
  storage.SetRootForTests(kRoot);
  storage.Init(ctx);

  char json[192];
  std::snprintf(json,
                sizeof(json),
                "{\"schema_version\":1,\"device_id\":\"%s\",\"password\":\"%s\"}",
                kDeviceId,
                kPassword);
  TEST_ASSERT_TRUE(storage.WriteFileAtomic("/cfg/mqtt.json", json));

  Util::Logger::ClearLastMessageForTests();
  mqtt.Init(ctx);
  TEST_ASSERT_TRUE(mqtt.IsConfiguredForTests());
  TEST_ASSERT_EQUAL_STRING("WAITING_WIFI", mqtt.GetStatusName());
  TEST_ASSERT_NULL(std::strstr(Util::Logger::GetLastMessageForTests(), kPassword));
  TEST_ASSERT_EQUAL_STRING("growerhub.ru", mqtt.GetHost());
  TEST_ASSERT_EQUAL_UINT16(8883, mqtt.GetPort());
  TEST_ASSERT_TRUE(mqtt.IsTls());

  mqtt.SetWifiReady(true);
  TEST_ASSERT_EQUAL_STRING("WAITING_TIME", mqtt.GetStatusName());
  Services::TimeFields fields{2026, 8, 1, 12, 0, 0, 6};
  time_service.SetTimeForTests(fields, 1785585600000ULL);
  mqtt.SetWifiReady(true);
  TEST_ASSERT_EQUAL_STRING("CONNECTING", mqtt.GetStatusName());
}

void test_mqtt_config_rejects_other_device_and_state_topic_is_scoped() {
  Services::MqttCredentialConfig config{};
  TEST_ASSERT_TRUE(Services::MqttCredentialConfigStore::Decode(
      "{\"schema_version\":1,\"device_id\":\"GROVIKA_040AB1\","
      "\"password\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}",
      &config));
  TEST_ASSERT_EQUAL_STRING(kDeviceId, config.device_id);
  TEST_ASSERT_FALSE(Services::MqttCredentialConfigStore::Decode(
      "{\"schema_version\":1,\"device_id\":\"GROVIKA_040AB1\","
      "\"password\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"} trailing",
      &config));
  TEST_ASSERT_FALSE(Services::MqttCredentialConfigStore::Decode(
      "{\"schema_version\":1,\"schema_version\":1,\"device_id\":\"GROVIKA_040AB1\","
      "\"password\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}",
      &config));

  CleanupMqttStorage();
  Services::StorageService storage;
  Core::Context ctx{};
  storage.SetRootForTests(kRoot);
  storage.Init(ctx);
  TEST_ASSERT_TRUE(storage.WriteFileAtomic(
      "/cfg/mqtt.json",
      "{\"schema_version\":1,\"device_id\":\"GROVIKA_000001\","
      "\"password\":\"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\"}"));
  Services::MqttCredentialConfig loaded{};
  TEST_ASSERT_EQUAL_INT(
      static_cast<int>(Services::MqttCredentialLoadResult::kDeviceIdMismatch),
      static_cast<int>(Services::MqttCredentialConfigStore::Load(&storage, kDeviceId, &loaded)));

  char topic[64];
  TEST_ASSERT_TRUE(Services::Topics::BuildStateTopic(topic, sizeof(topic), kDeviceId));
  TEST_ASSERT_EQUAL_STRING("gh/dev/GROVIKA_040AB1/state", topic);
  TEST_ASSERT_NULL(std::strstr(topic, "GROVIKA_000001"));
}
