#include "services/PumpDiagnostics.h"

#include <ArduinoJson.h>
#include <atomic>
#include <cstdio>
#include <cstring>
#include "services/StorageService.h"
#include "util/Logger.h"
#if defined(ARDUINO)
#include <Arduino.h>
#include <WiFi.h>
#include <esp_system.h>
#include <esp_core_dump.h>
#endif

namespace Services {
namespace {
constexpr char kLast[] = "/cfg/relay-last.json";
constexpr char kIncident[] = "/cfg/relay-incident.json";
constexpr const char* kStages[] = {"none","arm","output","mqtt","network","web","command","modules"};
constexpr const char* kResults[] = {"armed","stopped","deadline","loop_stall","interrupted","guard_fault"};
std::atomic<uint32_t> disconnects{0};

// RTC mozhet poteryatsya pri snyatii pitaniya. Dannye tolko dlya diagnostiki.
struct Breadcrumb {
  uint32_t command, ms, wifi, minimum, stage;
};
#if defined(ARDUINO)
RTC_NOINIT_ATTR volatile Breadcrumb crumb;
RTC_NOINIT_ATTR volatile uint32_t recovery_tag;
uint32_t Uptime() { return millis(); }
uint32_t FreeHeap() { return ESP.getFreeHeap(); }
uint32_t Minimum() { return ESP.getMinFreeHeap(); }
int32_t Signal() { return WiFi.status() == WL_CONNECTED ? WiFi.RSSI() : 0; }
uint32_t Reset() { return static_cast<uint32_t>(esp_reset_reason()); }
#else
volatile Breadcrumb crumb{};
uint32_t Uptime() { return 1234; }
uint32_t FreeHeap() { return 45200; }
uint32_t Minimum() { return 31200; }
int32_t Signal() { return -57; }
uint32_t Reset() { return 3; }
#endif

const char* ResetName(uint32_t code) {
#if defined(ARDUINO)
  switch (code) {
    case ESP_RST_POWERON: return "power_on";
    case ESP_RST_EXT: return "external";
    case ESP_RST_SW: return "software";
    case ESP_RST_PANIC: return "panic";
    case ESP_RST_INT_WDT: return "interrupt_watchdog";
    case ESP_RST_TASK_WDT: return "task_watchdog";
    case ESP_RST_WDT: return "watchdog";
    case ESP_RST_BROWNOUT: return "brownout";
    case ESP_RST_DEEPSLEEP: return "deep_sleep";
    default: return "unknown";
  }
#else
  return code == 3 ? "software" : "unknown";
#endif
}

uint32_t CommandTag(const char* id) {
  // Novaya komanda imeet otdelnyi correlation_id. Sam id v otchet ne popadaet.
  uint32_t tag = 2166136261u;
  for (; *id; ++id) tag = (tag ^ static_cast<uint8_t>(*id)) * 16777619u;
  return tag ? tag : 1;
}

template<typename T>
void Describe(JsonObject obj, const T& r) {
  obj["result"] = kResults[static_cast<unsigned>(r.result)];
  obj["start_utc_s"] = r.utc_s;
  obj["limit_ms"] = r.limit_ms;
  obj["start_uptime_ms"] = r.up_ms;
  obj["heap_start"] = r.free_heap;
  obj["heap_min"] = r.minimum;
  obj["rssi_start"] = r.rssi;
  obj["progress_ms"] = r.progress_ms;
  if (r.cut_ms) obj["cut_ms"] = r.cut_ms;
  obj["wifi_reason"] = r.wifi;
  obj["stage"] = kStages[static_cast<unsigned>(r.stage)];
  if (r.reset) obj["reset"] = ResetName(r.reset);
}
}

bool PumpDiagnostics::Save(const char* path, const Record& r) {
  StaticJsonDocument<512> doc;
  doc["id"] = r.command;
  doc["t"] = r.utc_s;
  doc["ms"] = r.limit_ms;
  doc["up"] = r.up_ms;
  doc["free"] = r.free_heap;
  doc["min"] = r.minimum;
  doc["dbm"] = r.rssi;
  doc["at"] = r.progress_ms;
  doc["cut"] = r.cut_ms;
  doc["wifi"] = r.wifi;
  doc["rst"] = r.reset;
  doc["step"] = static_cast<unsigned>(r.stage);
  doc["end"] = static_cast<unsigned>(r.result);
  char data[320]{};
  return !doc.overflowed() && serializeJson(doc, data, sizeof(data)) < sizeof(data) &&
         storage_->WriteFileAtomic(path, data);
}

bool PumpDiagnostics::Load(const char* path, Record& r) {
  if (!storage_->Exists(path)) return true;
  char data[320]{};
  StaticJsonDocument<512> doc;
  if (!storage_->ReadFile(path, data, sizeof(data)) || deserializeJson(doc, data) ||
      !doc["id"].is<uint32_t>() || !doc["id"].as<uint32_t>() ||
      !doc["step"].is<unsigned>() || doc["step"].as<unsigned>() > static_cast<unsigned>(Stage::Modules) ||
      !doc["end"].is<unsigned>() || doc["end"].as<unsigned>() > static_cast<unsigned>(End::Fault)) return false;
  r.command = doc["id"];
  r.utc_s = doc["t"];
  r.limit_ms = doc["ms"];
  r.up_ms = doc["up"];
  r.free_heap = doc["free"];
  r.minimum = doc["min"];
  r.rssi = doc["dbm"];
  r.progress_ms = doc["at"];
  r.cut_ms = doc["cut"];
  r.wifi = doc["wifi"];
  r.reset = doc["rst"];
  r.stage = static_cast<Stage>(doc["step"].as<unsigned>());
  r.result = static_cast<End>(doc["end"].as<unsigned>());
  return true;
}

void PumpDiagnostics::BeforeRestart(bool stalled) {
#if defined(ARDUINO)
  recovery_tag = stalled ? 0x47485354u : 0x47484e45u;
#else
  (void)stalled;
#endif
}

void PumpDiagnostics::Init(StorageService& storage) {
#if defined(ARDUINO)
  if (esp_reset_reason() == ESP_RST_SW) {
    if (recovery_tag == 0x47485354u) recovery_ = "loop_stall";
    if (recovery_tag == 0x47484e45u) recovery_ = "network";
  }
  recovery_tag = 0;
#if CONFIG_ESP_COREDUMP_ENABLE_TO_FLASH && CONFIG_ESP_COREDUMP_DATA_FORMAT_ELF
  // Svodka poslednei avarii mozhet otnositsya k bolee staroi sborke.
  size_t address = 0, size = 0;
  esp_core_dump_summary_t summary{};
  if (esp_core_dump_image_get(&address, &size) == ESP_OK &&
      esp_core_dump_image_check() == ESP_OK && esp_core_dump_get_summary(&summary) == ESP_OK) {
    crash_task_ = !std::strncmp(summary.exc_task, "loopTask", 8) ? "loopTask" :
                  !std::strncmp(summary.exc_task, "wifi", 4) ? "wifi" : "other";
    std::memcpy(crash_build_, summary.app_elf_sha256, sizeof(crash_build_) - 1);
    if (std::strspn(crash_build_, "0123456789abcdefABCDEF") != sizeof(crash_build_) - 1) crash_build_[0] = 0;
#if defined(__XTENSA__)
    // Smeshcheniya tolko v oblasti koda ESP32. Bez pamyati steka, registrov i argumentov.
    crash_cause_ = summary.ex_info.exc_cause;
    crash_corrupt_ = summary.exc_bt_info.corrupted;
    const auto offset = [this](uint32_t pc) {
      if (pc >= 0x40000000u && pc < 0x40400000u) crash_offsets_[crash_depth_++] = pc - 0x40000000u;
    };
    offset(summary.exc_pc);
    for (size_t i = 0; i < summary.exc_bt_info.depth && i < 16; ++i) offset(summary.exc_bt_info.bt[i]);
#endif
  }
#endif
#endif
  storage_ = &storage;
  last_ = incident_ = Record{};
  active_ = false;
  storage_ok_ = Load(kLast, last_) && Load(kIncident, incident_);
  if (storage_ok_ && last_.command && last_.result == End::Armed) {
    last_.reset = Reset();
    if (crumb.command == last_.command && crumb.stage <= static_cast<unsigned>(Stage::Modules)) {
      last_.stage = static_cast<Stage>(crumb.stage);
      last_.progress_ms = crumb.ms;
      last_.wifi = crumb.wifi;
      last_.minimum = crumb.minimum;
    }
    active_ = true;
    Finish(End::Interrupted);
  }
  crumb.command = 0;
  char line[128];
  std::snprintf(line, sizeof(line), "[GUARD] boot=%s storage=%u previous=%s", ResetName(Reset()),
                storage_ok_ ? 1u : 0u, last_.command ? kResults[static_cast<unsigned>(last_.result)] : "none");
  Util::Logger::Info(line);
}

bool PumpDiagnostics::Begin(const char* command, uint32_t limit_ms, uint64_t utc_ms) {
  if (active_ || !storage_ok_ || !command || !*command || CommandTag(command) == last_.command) return false;
  Record next{};
  next.command = CommandTag(command);
  next.utc_s = static_cast<uint32_t>(utc_ms / 1000ULL);
  next.limit_ms = limit_ms;
  next.up_ms = Uptime();
  next.free_heap = FreeHeap();
  next.minimum = Minimum();
  next.rssi = Signal();
  next.stage = Stage::Arm;
  if (!Save(kLast, next)) {
    storage_ok_ = false;
    Util::Logger::Info("[GUARD] start refused: journal write failed");
    return false;
  }
  last_ = next;
  active_ = true;
  slow_ = Stage::None;
  longest_gap_ms_ = 0;
  wifi_before_ = disconnects.load();
  last_sample_ms_ = Uptime();
  crumb.ms = 0;
  crumb.minimum = next.minimum;
  crumb.stage = static_cast<uint32_t>(Stage::Arm);
  crumb.wifi = 0;
  crumb.command = next.command;
  char line[128];
  std::snprintf(line, sizeof(line), "[GUARD] arm ms=%u heap=%u min=%u rssi=%d",
                unsigned(limit_ms), unsigned(next.free_heap), unsigned(next.minimum), int(next.rssi));
  Util::Logger::Info(line);
  return true;
}

void PumpDiagnostics::Disconnected(uint8_t reason) {
  // Wi-Fi callback rabotaet na drugoi zadache. Pishet tolko atomarnoe slovo.
  disconnects.store(((disconnects.load() + 256u) & ~255u) | reason);
}

void PumpDiagnostics::Mark(Stage stage) {
  if (!active_) return;
  const uint32_t now = Uptime();
  const uint32_t gap = now - last_.up_ms - last_.progress_ms;
  if (gap > longest_gap_ms_) {
    longest_gap_ms_ = gap;
    slow_ = last_.stage;
  }
  last_.stage = stage;
  last_.progress_ms = now - last_.up_ms;
  const uint32_t loss = disconnects.load();
  if (loss != wifi_before_ && !last_.wifi) last_.wifi = loss & 255;
  if (now - last_sample_ms_ >= 1000) {
    last_.minimum = Minimum();
    last_sample_ms_ = now;
  }
  crumb.ms = last_.progress_ms;
  crumb.stage = static_cast<uint32_t>(stage);
  crumb.wifi = last_.wifi;
  crumb.minimum = last_.minimum;
}

void PumpDiagnostics::Finish(End result, uint32_t cut_ms) {
  if (!active_) return;
  if (result != End::Interrupted) {
    Mark(Stage::None);
    if (longest_gap_ms_ >= 1000) last_.stage = slow_;
  }
  last_.result = result;
  last_.cut_ms = cut_ms;
  active_ = false;
  if (result == End::Stalled || result == End::Interrupted || result == End::Fault || last_.wifi) {
    incident_ = last_;
    storage_ok_ = Save(kIncident, incident_);
  }
  storage_ok_ = storage_ok_ && Save(kLast, last_);
  crumb.command = 0;
  char line[152];
  std::snprintf(line, sizeof(line), "[GUARD] end=%s cut_ms=%u last_ms=%u wifi=%u stage=%s saved=%u",
                kResults[static_cast<unsigned>(result)], unsigned(cut_ms), unsigned(last_.progress_ms), unsigned(last_.wifi),
                kStages[static_cast<unsigned>(last_.stage)], storage_ok_ ? 1u : 0u);
  Util::Logger::Info(line);
}

bool PumpDiagnostics::Report(char* out, size_t capacity, bool ready, bool on, bool pin, bool ota) const {
  StaticJsonDocument<2304> doc;
  doc["recovery"] = recovery_;
  if (crash_task_) {
    doc["saved_crash_task"] = crash_task_;
    doc["saved_crash_build"] = crash_build_;
#if defined(ARDUINO) && defined(__XTENSA__)
    doc["saved_crash_cause"] = crash_cause_;
    doc["trace_corrupt"] = crash_corrupt_;
    auto pcs = doc.createNestedArray("code_offsets");
    for (size_t i = 0; i < crash_depth_; ++i) pcs.add(crash_offsets_[i]);
#endif
  }
#if defined(ARDUINO)
  doc["stack_min"] = uxTaskGetStackHighWaterMark(nullptr);
#endif
  doc["pin_active"] = pin;
  doc["ota_blocks_pump"] = ota;
  doc["reset"] = ResetName(Reset());
  doc["uptime_s"] = Uptime() / 1000;
  doc["heap"] = FreeHeap();
  doc["heap_min"] = Minimum();
  doc["rssi"] = Signal();
  const uint32_t wifi = disconnects.load();
  doc["wifi_disconnects"] = wifi >> 8;
  doc["wifi_reason"] = wifi & 255;
  doc["storage_ok"] = storage_ok_;
  doc["guard_ready"] = ready;
  doc["output_on"] = on;
  if (last_.command) Describe(doc.createNestedObject("last"), last_);
  if (incident_.command) Describe(doc.createNestedObject("incident"), incident_);
  return out && capacity && !doc.overflowed() && serializeJson(doc, out, capacity) < capacity;
}
}
