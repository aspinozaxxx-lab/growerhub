#pragma once

#include <cstddef>
#include <cstdint>

namespace Services {

class StorageService;

enum class BrokerMode { kCloud, kReliable, kAutonomous, kUnavailable };

struct LocalBrokerProfile {
  static constexpr size_t kMaxDocument = 4608;
  BrokerMode mode = BrokerMode::kUnavailable;
  char host[96]{};
  uint16_t port = 8883;
  uint32_t policy_revision = 0;
  char password[64]{};
  char ca[2600]{};

  static const char* ModeName(BrokerMode mode);
  static BrokerMode ParseMode(const char* name);
  bool Decode(const char* document, const char* device_id);
  static bool IsFreshEnrollment(const char* document, const char* device_id, uint32_t now, uint32_t previous);
  void Load(StorageService* storage, const char* device_id);
  static bool Save(StorageService* storage, const char* document, const char* device_id, bool allow_cloud = false);
  static bool ChangeMode(StorageService* storage, const char* device_id, BrokerMode mode, uint32_t revision = 0, bool keep_local = false);
};

class BrokerSelection {
 public:
  void SetMode(BrokerMode mode);
  void LocalAttemptFailed(bool has_cloud_credentials, bool pump_active = false);
  void Connected();
  void PreferLocal();
  bool UsesLocal() const;
  bool IsCloudFallback() const;

 private:
  BrokerMode mode_ = BrokerMode::kUnavailable;
  unsigned int local_failures_ = 0;
  bool fallback_ = false;
};

}
