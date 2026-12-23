#include <unity.h>
#include <ArduinoJson.h>
#include <cstdio>
#include <cstring>

#include "core/Context.h"
#include "core/EventQueue.h"
#include "core/RuntimeHealth.h"
#include "modules/ActuatorModule.h"
#include "services/PumpDiagnostics.h"
#include "services/StorageService.h"

using Guard = Drivers::TimedRelay;
using Diag = Services::PumpDiagnostics;

void test_supervisor_deadlines_and_stop() {
  Core::RuntimeHealth health;
  const uint32_t t = UINT32_MAX - 10000;
  health.Progress(t);
  TEST_ASSERT_FALSE(health.Stalled(t + 44999));
  TEST_ASSERT_TRUE(health.Stalled(t + 45000));
  health.Progress(t, true);
  TEST_ASSERT_FALSE(health.Stalled(t + 179999));
  TEST_ASSERT_TRUE(health.Stalled(t + 180000));
  Guard output;
  output.Init(4, false);
  TEST_ASSERT_TRUE(output.Pulse(180000));
  output.InhibitForReset();
  TEST_ASSERT_FALSE(output.Ready());
  TEST_ASSERT_TRUE(output.Stop() == Guard::State::Fault);
  TEST_ASSERT_FALSE(output.Pulse(1000));
}

void test_supervisor_network_recovery() {
  using Action = Core::RuntimeHealth::Action;
  Core::RuntimeHealth h;
  TEST_ASSERT_TRUE(h.Observe(800000, false, false, false) == Action::None);
  const uint32_t t = UINT32_MAX - 150000;
  h.Observe(t, true, true, false);
  h.Observe(t + 120000, true, true, false);
  TEST_ASSERT_TRUE(h.RestartArmed());
  TEST_ASSERT_TRUE(h.Observe(t + 210000, false, false, true) == Action::None);
  TEST_ASSERT_TRUE(h.Observe(t + 211000, false, false, false) == Action::Radio);
  TEST_ASSERT_TRUE(h.Observe(t + 212000, false, false, false) == Action::None);
  TEST_ASSERT_TRUE(h.Observe(t + 420000, true, false, true) == Action::None);
  TEST_ASSERT_TRUE(h.Observe(t + 421000, true, false, false) == Action::Restart);
  TEST_ASSERT_TRUE(h.Observe(t + 850000, true, false, false) == Action::None);
  h.Observe(t + 851000, true, true, false);
  TEST_ASSERT_TRUE(h.Observe(t + 1300000, true, false, false) == Action::None);
}

void test_guard_finite_waveform() {
  uint32_t words[Guard::kWordCount]{};
  TEST_ASSERT_EQUAL(0, Guard::Encode(0, false, words, Guard::kWordCount));
  TEST_ASSERT_EQUAL(0, Guard::Encode(1, false, words, 1));
  TEST_ASSERT_EQUAL(0, Guard::Encode(3600001, false, words, Guard::kWordCount));
  const uint32_t lengths[] = {1, 999, 1000, 15999, 16000, 16001, 60000, 180000, 3600000};
  for (bool inverted : {false, true}) {
    for (uint32_t ms : lengths) {
      const auto count = Guard::Encode(ms, inverted, words, Guard::kWordCount);
      TEST_ASSERT_TRUE(count > 1 && count <= Guard::kWordCount);
      TEST_ASSERT_EQUAL_UINT32(0, words[count - 1]);
      uint32_t ticks = 0;
      for (size_t i = 0; i + 1 < count; ++i) {
        for (auto shift : {0, 16}) {
          const uint32_t half = (words[i] >> shift) & 0xffff;
          TEST_ASSERT_EQUAL(!inverted, (half >> 15) != 0);
          TEST_ASSERT_TRUE((half & 0x7fff) > 0);
          ticks += half & 0x7fff;
        }
      }
      TEST_ASSERT_EQUAL_UINT32(4 * ms, ticks);
    }
  }
}

void test_guard_interrupt_without_main_loop() {
  Core::Context ctx{};
  Core::EventQueue queue;
  ctx.event_queue = &queue;
  Modules::ActuatorModule actuator;
  actuator.Init(ctx);
  Guard& relay = actuator.RelayForTests();
  TEST_ASSERT_TRUE(actuator.StartPump(60, "start"));
  Core::Event ev{};
  TEST_ASSERT_TRUE(queue.Pop(ev) && ev.type == Core::EventType::kPumpStarted);
  relay.InterruptForTest(Guard::kStallUs - 1);
  TEST_ASSERT_TRUE(relay.EnergizedForTest());
  TEST_ASSERT_FALSE(actuator.StartPump(60, "second"));
  relay.InterruptForTest(Guard::kStallUs);
  TEST_ASSERT_FALSE(relay.EnergizedForTest());
  TEST_ASSERT_FALSE(actuator.IsPumpRunning());
  TEST_ASSERT_FALSE(actuator.GetManualWateringState().active);
  TEST_ASSERT_FALSE(actuator.StartPump(60, "second"));
  TEST_ASSERT_FALSE(queue.Pop(ev));
  actuator.OnTick(ctx, 21000);
  actuator.OnTick(ctx, 21001);
  actuator.StopPump("stop");
  TEST_ASSERT_TRUE(queue.Pop(ev) && ev.type == Core::EventType::kPumpStopped);
  TEST_ASSERT_FALSE(queue.Pop(ev));
  TEST_ASSERT_FALSE(relay.EnergizedForTest());
}

void test_guard_short_pulse_and_wrap() {
  Guard g;
  g.Init(4, false);
  const uint32_t start = UINT32_MAX - 900000u;
  g.InterruptForTest(start);
  TEST_ASSERT_TRUE(g.Pulse(1500));
  g.InterruptForTest(start + 1499999u);
  TEST_ASSERT_TRUE(g.EnergizedForTest());
  g.InterruptForTest(start + 1500000u);
  TEST_ASSERT_FALSE(g.EnergizedForTest());
  TEST_ASSERT_TRUE(g.Stop() == Guard::State::Deadline);
  TEST_ASSERT_TRUE(g.Pulse(180000));
  g.InterruptForTest(start + 1500000u + Guard::kStallUs);
  TEST_ASSERT_TRUE(g.Stop() == Guard::State::Stalled);
}

void test_guard_pulses_cannot_be_extended() {
  Guard g;
  g.Init(4, false);
  uint32_t now = 0;
  for (uint32_t ms : {180000u, 180000u, 180000u, 60000u, 3600000u}) {
    g.InterruptForTest(now * 1000u);
    TEST_ASSERT_TRUE(g.Pulse(ms));
    for (uint32_t step = 1000; step < ms; step += 1000) {
      TEST_ASSERT_TRUE(g.Refresh(now + step) == Guard::State::On);
      TEST_ASSERT_FALSE(g.Pulse(ms));
    }
    g.InterruptForTest((now + ms) * 1000u);
    TEST_ASSERT_FALSE(g.EnergizedForTest());
    TEST_ASSERT_TRUE(g.Stop() == Guard::State::Deadline);
    now += ms + 300000;
  }
}

void test_guard_refuse_if_unavailable() {
  Guard g;
  TEST_ASSERT_FALSE(g.Pulse(1000));
  g.Init(4, false);
  TEST_ASSERT_FALSE(g.Pulse(0));
  TEST_ASSERT_FALSE(g.Pulse(UINT32_MAX));
  TEST_ASSERT_TRUE(g.Pulse(1000));
  TEST_ASSERT_TRUE(g.Stop() == Guard::State::On);
  TEST_ASSERT_FALSE(g.EnergizedForTest());
  TEST_ASSERT_TRUE(g.Pulse(20000));
  g.FailForTest();
  TEST_ASSERT_TRUE(g.Refresh(5) == Guard::State::Fault);
  TEST_ASSERT_FALSE(g.EnergizedForTest());
  g.Stop();
  TEST_ASSERT_FALSE(g.Pulse(20000));
}

void test_pump_journal_after_power_loss() {
  std::remove("test/tmp/test_guard/cfg/relay-last.json");
  std::remove("test/tmp/test_guard/cfg/relay-incident.json");
  Core::Context ctx{};
  Services::StorageService disk;
  disk.SetRootForTests("test/tmp/test_guard");
  disk.Init(ctx);
  Diag before;
  before.Init(disk);
  ctx.pump_diagnostics = &before;
  Modules::ActuatorModule first;
  first.Init(ctx);
  TEST_ASSERT_TRUE(first.StartPump(60, "private-correlation"));
  Diag::Disconnected(200);
  before.Mark(Diag::Stage::Mqtt);

  // Novyi ekzemplyar ne dolzhen prodolzhat prervannyi impuls.
  Diag after;
  after.Init(disk);
  ctx.pump_diagnostics = &after;
  Modules::ActuatorModule second;
  second.Init(ctx);
  TEST_ASSERT_FALSE(second.IsPumpRunning());
  TEST_ASSERT_FALSE(second.StartPump(60, "private-correlation"));
  TEST_ASSERT_TRUE(second.StartPump(1, "new-command"));
  second.OnTick(ctx, 1000);
  TEST_ASSERT_FALSE(second.IsPumpRunning());
  Diag later;
  later.Init(disk);
  char out[1024]{};
  TEST_ASSERT_TRUE(later.Report(out, sizeof(out), true, false));
  TEST_ASSERT_NULL(std::strstr(out, "private-correlation"));
  TEST_ASSERT_NULL(std::strstr(out, "new-command"));
  StaticJsonDocument<2048> doc;
  TEST_ASSERT_FALSE(deserializeJson(doc, out));
  TEST_ASSERT_EQUAL_STRING("deadline", doc["last"]["result"].as<const char*>());
  TEST_ASSERT_EQUAL_STRING("interrupted", doc["incident"]["result"].as<const char*>());
  TEST_ASSERT_EQUAL_STRING("mqtt", doc["incident"]["stage"].as<const char*>());
  TEST_ASSERT_EQUAL(200, doc["incident"]["wifi_reason"].as<unsigned>());
  TEST_ASSERT_EQUAL(60000, doc["incident"]["limit_ms"].as<unsigned>());
  TEST_ASSERT_FALSE(later.Report(out, 20, true, false));
}

void test_guard_stall_persists_and_bad_journal_refuses() {
  std::remove("test/tmp/test_guard_failure/cfg/relay-last.json");
  std::remove("test/tmp/test_guard_failure/cfg/relay-incident.json");
  Core::Context ctx{};
  Services::StorageService disk;
  disk.SetRootForTests("test/tmp/test_guard_failure");
  disk.Init(ctx);
  Diag diag;
  diag.Init(disk);
  ctx.pump_diagnostics = &diag;
  Modules::ActuatorModule pump;
  pump.Init(ctx);
  TEST_ASSERT_TRUE(pump.StartPump(UINT32_MAX, "case-1"));
  TEST_ASSERT_EQUAL(3600, pump.GetManualWateringState().duration_s);
  pump.RelayForTests().InterruptForTest(Guard::kStallUs);
  pump.OnTick(ctx, 60000);
  TEST_ASSERT_FALSE(pump.StartPump(60, "case-1"));
  char out[1024]{};
  TEST_ASSERT_TRUE(diag.Report(out, sizeof(out), true, false));
  TEST_ASSERT_NOT_NULL(std::strstr(out, "loop_stall"));
  TEST_ASSERT_NOT_NULL(std::strstr(out, "\"cut_ms\":10000"));
  TEST_ASSERT_TRUE(disk.WriteFileAtomic("/cfg/relay-last.json", "{\"id\":99,\"end\":222}"));
  Diag corrupt;
  corrupt.Init(disk);
  ctx.pump_diagnostics = &corrupt;
  Modules::ActuatorModule disabled;
  disabled.Init(ctx);
  TEST_ASSERT_FALSE(disabled.GuardReady());
  TEST_ASSERT_FALSE(disabled.StartPump(60, "case-2"));
  TEST_ASSERT_FALSE(disabled.IsPumpRunning());
}
