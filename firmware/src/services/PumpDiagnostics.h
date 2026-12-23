#pragma once

#include <cstddef>
#include <cstdint>

namespace Services {

class StorageService;

class PumpDiagnostics {
 public:
  enum class Stage : uint8_t { None, Arm, Output, Mqtt, Network, Web, Command, Modules };
  enum class End : uint8_t { Armed, Stopped, Deadline, Stalled, Interrupted, Fault };

  void Init(StorageService& storage);
  bool Begin(const char* command, uint32_t limit_ms, uint64_t utc_ms);
  void Mark(Stage stage);
  void Finish(End result, uint32_t cut_ms = 0);
  static void Disconnected(uint8_t reason);
  static void BeforeRestart(bool stalled);
  bool Report(char* out, size_t capacity, bool ready, bool on, bool pin = false, bool ota = false) const;
  bool Healthy() const { return storage_ok_; }

 private:
  struct Record {
    uint32_t command = 0;
    uint32_t utc_s = 0;
    uint32_t limit_ms = 0;
    uint32_t up_ms = 0;
    uint32_t free_heap = 0;
    uint32_t minimum = 0;
    int32_t rssi = 0;
    uint32_t progress_ms = 0;
    uint32_t cut_ms = 0;
    uint32_t wifi = 0;
    uint32_t reset = 0;
    Stage stage = Stage::None;
    End result = End::Armed;
  };
  bool Save(const char* path, const Record& record);
  bool Load(const char* path, Record& record);
  StorageService* storage_ = nullptr;
  Record last_{};
  Record incident_{};
  bool storage_ok_ = false;
  bool active_ = false;
  const char* recovery_ = "none";
  const char* crash_task_ = nullptr;
  char crash_build_[17]{};
#if defined(ARDUINO) && defined(__XTENSA__)
  uint32_t crash_cause_ = 0;
  uint32_t crash_offsets_[17]{};
  uint8_t crash_depth_ = 0;
  bool crash_corrupt_ = false;
#endif
  uint32_t wifi_before_ = 0;
  uint32_t last_sample_ms_ = 0;
  uint32_t longest_gap_ms_ = 0;
  Stage slow_ = Stage::None;
};

}
