#include <cstring>
#include <unity.h>

#include "config/HardwareProfile.h"
#include "core/Context.h"
#include "core/EventQueue.h"
#include "core/Scheduler.h"
#include "modules/ActuatorModule.h"
#include "modules/SensorHubModule.h"
#include "modules/StateModule.h"
#include "services/MqttService.h"
#include "services/TimeService.h"

// Bufer dlya feykovyh ADC vyborok pochvy.
static uint16_t g_samples_hub[9];
// Indeks vyborok dlya feykovogo ADC.
static size_t g_index_hub;
// Buffer payload state dlya proverok.
static char g_last_topic[128];
static char g_state_payload[512];
static int g_publish_count = 0;
static int g_dht_read_count = 0;
// ID ustroystva dlya testov.
static const char* kDeviceId = "grovika_040AB1";

// Zapolnyaet bufer vyborok pochvennogo datchika.
static void FillSamplesHub(uint16_t value) {
  for (size_t i = 0; i < 9; ++i) {
    g_samples_hub[i] = value;
  }
  g_index_hub = 0;
}

// Feykovyi ADC dlya pochvennyh datchikov.
static uint16_t FakeAdcHub(uint8_t pin) {
  (void)pin;
  uint16_t value = g_samples_hub[g_index_hub % 9];
  g_index_hub++;
  return value;
}

// Hook dlya perехvata MQTT publish.
static void PublishHook(const char* topic, const char* payload, bool retain, int qos) {
  (void)topic;
  (void)retain;
  (void)qos;
  ++g_publish_count;
  if (topic) {
    std::strncpy(g_last_topic, topic, sizeof(g_last_topic) - 1);
    g_last_topic[sizeof(g_last_topic) - 1] = '\0';
  } else {
    g_last_topic[0] = '\0';
  }
  if (!payload) {
    g_state_payload[0] = '\0';
    return;
  }
  std::strncpy(g_state_payload, payload, sizeof(g_state_payload) - 1);
  g_state_payload[sizeof(g_state_payload) - 1] = '\0';
}

// Feykovoe uspeshnoe chtenie DHT so schetchikom vyzovov.
static bool CountedDhtRead(float* out_temp_c, float* out_humidity) {
  ++g_dht_read_count;
  if (!out_temp_c || !out_humidity) {
    return false;
  }
  *out_temp_c = 23.0f;
  *out_humidity = 55.0f;
  return true;
}

// Zapusk odnogo tikа skanera s obnovleniem datchikov.
static void RunTick(Core::Scheduler& scheduler,
                    Modules::SensorHubModule& hub,
                    Core::Context& ctx,
                    uint32_t now_ms) {
  scheduler.Tick(ctx, now_ms);
  hub.OnTick(ctx, now_ms);
}

// Proverka blokirovki skanirovaniya pri rabote nasosa.
void test_sensor_hub_pump_block() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Modules::SensorHubModule hub;
  Config::HardwareProfile hw = Config::GetHardwareProfile();
  hw.has_dht22 = false;
  hw.dht_auto_reboot_on_fail = false;

  Core::Context ctx{&scheduler, &queue, nullptr, nullptr, nullptr, nullptr, &hub, nullptr, &hw, kDeviceId};
  hub.Init(ctx);
  Drivers::Rj9PortScanner* scanner = hub.GetScanner();
  scanner->SetAdcReader(&FakeAdcHub);

  FillSamplesHub(2000);
  RunTick(scheduler, hub, ctx, 5000);
  RunTick(scheduler, hub, ctx, 10000);
  RunTick(scheduler, hub, ctx, 15000);
  TEST_ASSERT_TRUE(scanner->IsDetected(0));

  Core::Event pump_start{};
  pump_start.type = Core::EventType::kPumpStarted;
  pump_start.value = 16000;
  hub.OnEvent(ctx, pump_start);

  FillSamplesHub(4095);
  RunTick(scheduler, hub, ctx, 20000);
  RunTick(scheduler, hub, ctx, 25000);
  RunTick(scheduler, hub, ctx, 30000);
  TEST_ASSERT_TRUE(scanner->IsDetected(0));

  Core::Event pump_stop{};
  pump_stop.type = Core::EventType::kPumpStopped;
  pump_stop.value = 31000;
  hub.OnEvent(ctx, pump_stop);

  hub.OnTick(ctx, 31000);
  hub.OnTick(ctx, 32999);
  TEST_ASSERT_TRUE(scanner->IsDetected(0));
  hub.OnTick(ctx, 33000);
  RunTick(scheduler, hub, ctx, 35000);
  RunTick(scheduler, hub, ctx, 40000);
  RunTick(scheduler, hub, ctx, 45000);
  TEST_ASSERT_FALSE(scanner->IsDetected(0));
}

// Proverka ostanovki aktivnogo oprosa DHT pri rabote nasosa.
void test_sensor_hub_pauses_dht_while_pump_runs() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Modules::SensorHubModule hub;
  Config::HardwareProfile hw = Config::GetHardwareProfile();
  hw.has_dht22 = true;
  hw.dht_auto_reboot_on_fail = false;

  Core::Context ctx{&scheduler, &queue, nullptr, nullptr, nullptr, nullptr, &hub, nullptr, &hw, kDeviceId};
  hub.Init(ctx);
  Drivers::Dht22Sensor* dht = hub.GetDhtSensor();
  TEST_ASSERT_NOT_NULL(dht);
  g_dht_read_count = 0;
  dht->SetReadHook(&CountedDhtRead);

  hub.OnTick(ctx, 1000);
  TEST_ASSERT_EQUAL_INT(1, g_dht_read_count);

  Core::Event pump_start{};
  pump_start.type = Core::EventType::kPumpStarted;
  hub.OnEvent(ctx, pump_start);
  hub.OnTick(ctx, 6000);
  hub.OnTick(ctx, 11000);
  TEST_ASSERT_EQUAL_INT(1, g_dht_read_count);

  Core::Event pump_stop{};
  pump_stop.type = Core::EventType::kPumpStopped;
  hub.OnEvent(ctx, pump_stop);
  hub.OnTick(ctx, 11001);
  TEST_ASSERT_EQUAL_INT(1, g_dht_read_count);
  hub.OnTick(ctx, 13001);
  TEST_ASSERT_EQUAL_INT(2, g_dht_read_count);
}

void test_dht_capture_deadline_and_checksum() {
  using Sensor = Drivers::Dht22Sensor;
  using Error = Sensor::ReadError;
  TEST_ASSERT_FALSE(Config::GetHardwareProfile().dht_auto_reboot_on_fail);
  float t = 0, rh = 0;
  uint32_t us = 0;
  uint16_t pulses[83]{};
  auto capture = [&](bool high) {
    return Sensor::SimulateFrame(pulses, high, UINT32_MAX-900, t, rh, us);
  };
  TEST_ASSERT_TRUE(capture(true) == Error::kNoResponse);
  TEST_ASSERT_TRUE(us <= 152);
  TEST_ASSERT_TRUE(capture(false) == Error::kTimeout);
  TEST_ASSERT_TRUE(us <= 152);
  pulses[0] = 30;
  pulses[1] = pulses[2] = 80;
  const uint8_t bytes[] = {2, 13, 128, 45, 188};
  for (int bit = 0; bit < 40; ++bit) {
    pulses[3 + bit * 2] = 50;
    pulses[4 + bit * 2] = (bytes[bit / 8] & (128 >> (bit % 8))) ? 70 : 26;
  }
  TEST_ASSERT_TRUE(capture(false) == Error::kNone);
  TEST_ASSERT_FLOAT_WITHIN(0.01f, -4.5f, t);
  TEST_ASSERT_FLOAT_WITHIN(0.01f, 52.5f, rh);
  pulses[82] = 70;
  TEST_ASSERT_TRUE(capture(false) == Error::kChecksum);
  pulses[13] = 60000;
  TEST_ASSERT_TRUE(capture(false) == Error::kTimeout);
  TEST_ASSERT_TRUE(us < 1100);
  for (unsigned i = 3; i < 83; ++i) pulses[i] = 85;
  TEST_ASSERT_TRUE(capture(false) == Error::kTimeout);
  TEST_ASSERT_TRUE(us <= 6002);
}

// Proverka state payload dlya soil i DHT.
void test_state_soil_serialization() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Services::MqttService mqtt;
  Services::TimeService time_service;
  Modules::ActuatorModule actuator;
  Modules::SensorHubModule hub;
  Modules::StateModule state;
  Config::HardwareProfile hw = Config::GetHardwareProfile();
  hw.has_dht22 = true;

  Core::Context ctx{&scheduler, &queue, &mqtt, nullptr, &time_service, &actuator, &hub, &state, &hw, kDeviceId};
  mqtt.Init(ctx);
  mqtt.SetConnectedForTests(true);
  mqtt.SetPublishHook(&PublishHook);

  Services::TimeFields fields{2025, 1, 1, 0, 0, 0, 3};
  time_service.SetTimeForTests(fields, 1735689600000ULL);

  actuator.Init(ctx);
  hub.Init(ctx);
  state.Init(ctx);

  Drivers::Rj9PortScanner* scanner = hub.GetScanner();
  scanner->SetAdcReader(&FakeAdcHub);
  Drivers::Dht22Sensor* dht = hub.GetDhtSensor();
  if (dht) {
    dht->SetReadHook([](float* out_temp_c, float* out_humidity) {
      if (!out_temp_c || !out_humidity) {
        return false;
      }
      *out_temp_c = 24.5f;
      *out_humidity = 60.1f;
      return true;
    });
  }
  FillSamplesHub(2000);
  RunTick(scheduler, hub, ctx, 5000);
  RunTick(scheduler, hub, ctx, 10000);
  RunTick(scheduler, hub, ctx, 15000);

  g_state_payload[0] = '\0';
  state.PublishState(true);
  TEST_ASSERT_EQUAL_STRING("gh/dev/grovika_040AB1/state", g_last_topic);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"soil\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"hw_profile\":\"esp32dev\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"port\":0") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"port\":1") == nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"detected\":true") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"percent\":") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"light\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"status\":\"off\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"air\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"available\":true") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"air\":{\"available\":true,\"status\":\"OK\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"status\":\"OK\"") != nullptr);
}

// Proverka edinogo soil-datchika i DHT pinov osnovnogo profilya.
void test_hardware_profile_sensor_pins() {
  const Config::HardwareProfile& profile = Config::GetHardwareProfile();
  TEST_ASSERT_EQUAL_UINT8(1, profile.soil_port_count);
  TEST_ASSERT_EQUAL_UINT8(34, profile.pins.soil_adc_pins[0]);
  TEST_ASSERT_TRUE(profile.has_dht22);
  TEST_ASSERT_EQUAL_UINT8(15, profile.pins.dht_pin);
}

// Proverka service events i statusa ERROR pri oshibke air-datchika bez reboota.
void test_dht_error_event_without_reboot() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Services::MqttService mqtt;
  Modules::SensorHubModule hub;
  Config::HardwareProfile hw = Config::GetHardwareProfile();
  hw.has_dht22 = true;
  hw.dht_auto_reboot_on_fail = false;

  Core::Context ctx{&scheduler, &queue, &mqtt, nullptr, nullptr, nullptr, &hub, nullptr, &hw, kDeviceId};
  mqtt.Init(ctx);
  mqtt.SetConnectedForTests(true);
  mqtt.SetPublishHook(&PublishHook);
  hub.Init(ctx);

  Drivers::Dht22Sensor* dht = hub.GetDhtSensor();
  TEST_ASSERT_NOT_NULL(dht);
  dht->SetReadHook([](float* out_temp_c, float* out_humidity) {
    if (!out_temp_c || !out_humidity) {
      return false;
    }
    *out_temp_c = NAN;
    *out_humidity = NAN;
    return true;
  });

  g_last_topic[0] = '\0';
  g_state_payload[0] = '\0';
  hub.OnTick(ctx, 0);
  TEST_ASSERT_TRUE(std::strstr(g_last_topic, "/events") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"type\":\"SENSOR_READ_ERROR\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"error_code\":\"invalid_frame\"") != nullptr);

  Modules::SensorHubModule::DhtReading reading{};
  TEST_ASSERT_TRUE(hub.GetDhtReading(&reading));
  TEST_ASSERT_EQUAL_INT(static_cast<int>(Modules::SensorHubModule::SensorStatus::kError),
                        static_cast<int>(reading.status));
}

// Proverka safe obrabotki oshibki chteniya air-datchika bez padeniya.
void test_dht_read_failed_reports_error() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Services::MqttService mqtt;
  Modules::SensorHubModule hub;
  Config::HardwareProfile hw = Config::GetHardwareProfile();
  hw.has_dht22 = true;
  hw.dht_auto_reboot_on_fail = false;

  Core::Context ctx{&scheduler, &queue, &mqtt, nullptr, nullptr, nullptr, &hub, nullptr, &hw, kDeviceId};
  mqtt.Init(ctx);
  mqtt.SetConnectedForTests(true);
  mqtt.SetPublishHook(&PublishHook);
  hub.Init(ctx);

  Drivers::Dht22Sensor* dht = hub.GetDhtSensor();
  TEST_ASSERT_NOT_NULL(dht);
  dht->SetForcedErrorForTests(Drivers::Dht22Sensor::ReadError::kReadFailed);
  dht->SetReadHook([](float* out_temp_c, float* out_humidity) {
    (void)out_temp_c;
    (void)out_humidity;
    return false;
  });

  g_last_topic[0] = '\0';
  g_state_payload[0] = '\0';
  hub.OnTick(ctx, 0);
  TEST_ASSERT_TRUE(std::strstr(g_last_topic, "/events") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"type\":\"SENSOR_READ_ERROR\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"error_code\":\"read_failed\"") != nullptr);

  Modules::SensorHubModule::DhtReading reading{};
  TEST_ASSERT_TRUE(hub.GetDhtReading(&reading));
  TEST_ASSERT_EQUAL_INT(static_cast<int>(Modules::SensorHubModule::SensorStatus::kError),
                        static_cast<int>(reading.status));
}

// Proverka startup grace dlya air-datchika pri otsutstvii otveta.
void test_dht_startup_grace_delays_disconnected() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Services::MqttService mqtt;
  Modules::SensorHubModule hub;
  Config::HardwareProfile hw = Config::GetHardwareProfile();
  hw.has_dht22 = true;
  hw.dht_auto_reboot_on_fail = true;

  Core::Context ctx{&scheduler, &queue, &mqtt, nullptr, nullptr, nullptr, &hub, nullptr, &hw, kDeviceId};
  mqtt.Init(ctx);
  mqtt.SetConnectedForTests(true);
  mqtt.SetPublishHook(&PublishHook);
  hub.Init(ctx);

  Drivers::Dht22Sensor* dht = hub.GetDhtSensor();
  TEST_ASSERT_NOT_NULL(dht);
  dht->SetForcedErrorForTests(Drivers::Dht22Sensor::ReadError::kNoResponse);
  dht->SetReadHook([](float* out_temp_c, float* out_humidity) {
    (void)out_temp_c;
    (void)out_humidity;
    return false;
  });

  g_last_topic[0] = '\0';
  g_state_payload[0] = '\0';

  hub.OnTick(ctx, 0);
  Modules::SensorHubModule::DhtReading reading{};
  TEST_ASSERT_TRUE(hub.GetDhtReading(&reading));
  TEST_ASSERT_EQUAL_INT(static_cast<int>(Modules::SensorHubModule::SensorStatus::kOk),
                        static_cast<int>(reading.status));
  TEST_ASSERT_EQUAL_CHAR('\0', g_last_topic[0]);

  hub.OnTick(ctx, 5000);
  hub.OnTick(ctx, 10000);
  hub.OnTick(ctx, 15000);
  hub.OnTick(ctx, 20000);
  hub.OnTick(ctx, 25000);
  TEST_ASSERT_TRUE(hub.GetDhtReading(&reading));
  TEST_ASSERT_EQUAL_INT(static_cast<int>(Modules::SensorHubModule::SensorStatus::kOk),
                        static_cast<int>(reading.status));
  TEST_ASSERT_EQUAL_CHAR('\0', g_last_topic[0]);

  hub.OnTick(ctx, 30000);
  TEST_ASSERT_TRUE(hub.GetDhtReading(&reading));
  TEST_ASSERT_EQUAL_INT(static_cast<int>(Modules::SensorHubModule::SensorStatus::kDisconnected),
                        static_cast<int>(reading.status));
  TEST_ASSERT_EQUAL_CHAR('\0', g_last_topic[0]);
}

// Proverka pump status i started_at v state.
void test_state_pump_status_and_started_at() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Services::MqttService mqtt;
  Services::TimeService time_service;
  Modules::ActuatorModule actuator;
  Modules::StateModule state;
  Config::HardwareProfile hw = Config::GetHardwareProfile();

  Core::Context ctx{&scheduler, &queue, &mqtt, nullptr, &time_service, &actuator, nullptr, &state, &hw, kDeviceId};
  mqtt.Init(ctx);
  mqtt.SetConnectedForTests(true);
  mqtt.SetPublishHook(&PublishHook);

  Services::TimeFields fields{2025, 1, 1, 0, 0, 0, 3};
  time_service.SetTimeForTests(fields, 1735689600000ULL);

  actuator.Init(ctx);
  state.Init(ctx);

  TEST_ASSERT_TRUE(actuator.StartPump(30, "corr"));
  g_state_payload[0] = '\0';
  state.PublishState(true);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"pump\":{\"status\":\"on\"") != nullptr);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"started_at\":\"2025-01-01T00:00:00Z\"") != nullptr);

  actuator.StopPump("corr");
  g_state_payload[0] = '\0';
  state.PublishState(true);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"pump\":{\"status\":\"off\"") != nullptr);
}

// Proverka nemedlennoj publikacii state pri perehode nasosa.
void test_state_publishes_on_pump_transition() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Services::MqttService mqtt;
  Modules::ActuatorModule actuator;
  Modules::StateModule state;
  Config::HardwareProfile hw = Config::GetHardwareProfile();

  Core::Context ctx{&scheduler, &queue, &mqtt, nullptr, nullptr, &actuator, nullptr, &state, &hw, kDeviceId};
  mqtt.Init(ctx);
  mqtt.SetConnectedForTests(true);
  mqtt.SetPublishHook(&PublishHook);
  actuator.Init(ctx);
  state.Init(ctx);

  g_publish_count = 0;
  state.OnTick(ctx, 1000);
  TEST_ASSERT_EQUAL_INT(1, g_publish_count);

  TEST_ASSERT_TRUE(actuator.StartPump(30, "transition"));
  Core::Event pump_start{};
  pump_start.type = Core::EventType::kPumpStarted;
  state.OnEvent(ctx, pump_start);
  state.OnTick(ctx, 1001);
  TEST_ASSERT_EQUAL_INT(2, g_publish_count);
  TEST_ASSERT_NOT_NULL(std::strstr(g_state_payload, "\"pump\":{\"status\":\"on\""));

  state.OnTick(ctx, 1002);
  TEST_ASSERT_EQUAL_INT(2, g_publish_count);
  mqtt.SetConnectedForTests(false);
  state.OnTick(ctx, 1003);
  TEST_ASSERT_EQUAL_INT(2, g_publish_count);
  mqtt.SetConnectedForTests(true);
  state.OnTick(ctx, 1004);
  TEST_ASSERT_EQUAL_INT(3, g_publish_count);
  TEST_ASSERT_NOT_NULL(std::strstr(g_state_payload, "\"pump\":{\"status\":\"on\""));

  actuator.StopPump("transition");
  Core::Event pump_stop{};
  pump_stop.type = Core::EventType::kPumpStopped;
  state.OnEvent(ctx, pump_stop);
  state.OnTick(ctx, 1005);
  TEST_ASSERT_EQUAL_INT(4, g_publish_count);
  TEST_ASSERT_NOT_NULL(std::strstr(g_state_payload, "\"pump\":{\"status\":\"off\""));
}

// Proverka null started_at pri otsutstvii vremeni.
void test_state_started_at_null_without_time() {
  Core::Scheduler scheduler;
  Core::EventQueue queue;
  Services::MqttService mqtt;
  Services::TimeService time_service;
  Modules::ActuatorModule actuator;
  Modules::StateModule state;
  Config::HardwareProfile hw = Config::GetHardwareProfile();

  Core::Context ctx{&scheduler, &queue, &mqtt, nullptr, &time_service, &actuator, nullptr, &state, &hw, kDeviceId};
  mqtt.Init(ctx);
  mqtt.SetConnectedForTests(true);
  mqtt.SetPublishHook(&PublishHook);

  time_service.SetSyncedForTests(false);

  actuator.Init(ctx);
  state.Init(ctx);

  TEST_ASSERT_TRUE(actuator.StartPump(30, "corr-null"));
  g_state_payload[0] = '\0';
  state.PublishState(true);
  TEST_ASSERT_TRUE(std::strstr(g_state_payload, "\"started_at\":null") != nullptr);
}
