#include "services/LocalBrokerProfile.h"

#include <ArduinoJson.h>
#include <cctype>
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>
#include "services/StorageService.h"

namespace Services {
namespace {
constexpr char kProfile[] = "/cfg/broker.json";
constexpr char kManaged[] = "/cfg/broker-managed";
constexpr unsigned kFailuresBeforeFallback = 3;

bool LocalHost(const char* host) {
  if (!host || !*host || std::strlen(host) >= sizeof(LocalBrokerProfile::host)) return false;
  unsigned a, b, c, d;
  char tail;
  if (std::sscanf(host, "%u.%u.%u.%u%c", &a, &b, &c, &d, &tail) == 4) {
    return b <= 255 && c <= 255 && d <= 254 &&
        (a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168));
  }
  const std::string name(host);
  const bool private_name = name.find('.') == std::string::npos ||
      (name.size() > 6 && name.compare(name.size() - 6, 6, ".local") == 0);
  if (!private_name || !std::isalpha(static_cast<unsigned char>(host[0]))) return false;
  for (const unsigned char ch : name) if (!std::isalnum(ch) && ch != '-' && ch != '.') return false;
  return name.back() != '-' && name.find("..") == std::string::npos;
}

bool Password(const char* value) {
  if (!value || std::strlen(value) != 43) return false;
  for (const char* p = value; *p; ++p) {
    if (!std::isalnum(static_cast<unsigned char>(*p)) && *p != '_' && *p != '-') return false;
  }
  return true;
}

bool Certificate(const char* pem) {
  if (!pem || std::strlen(pem) >= sizeof(LocalBrokerProfile::ca)) return false;
  return std::strncmp(pem, "-----BEGIN CERTIFICATE-----\n", 28) == 0 &&
      std::strstr(pem, "\n-----END CERTIFICATE-----") && !std::strstr(pem, "PRIVATE KEY");
}
}

const char* LocalBrokerProfile::ModeName(BrokerMode mode) {
  switch (mode) {
    case BrokerMode::kCloud: return "cloud";
    case BrokerMode::kReliable: return "reliability";
    case BrokerMode::kAutonomous: return "autonomous";
    default: return "unavailable";
  }
}

BrokerMode LocalBrokerProfile::ParseMode(const char* name) {
  if (name && !std::strcmp(name, "cloud")) return BrokerMode::kCloud;
  if (name && !std::strcmp(name, "reliability")) return BrokerMode::kReliable;
  if (name && !std::strcmp(name, "autonomous")) return BrokerMode::kAutonomous;
  return BrokerMode::kUnavailable;
}

bool LocalBrokerProfile::Decode(const char* raw, const char* device_id) {
  mode = BrokerMode::kUnavailable;
  if (!raw || !device_id || std::strlen(raw) >= kMaxDocument) return false;
  DynamicJsonDocument doc(kMaxDocument + 512);
  if (deserializeJson(doc, raw) || !doc.is<JsonObject>() || !doc["v"].is<int>() ||
      doc["v"].as<int>() != 1 || std::strcmp(doc["device_id"] | "", device_id)) return false;
  const BrokerMode selected = ParseMode(doc["mode"]);
  policy_revision = doc["revision"] | 0u;
  if (selected == BrokerMode::kUnavailable) return false;
  host[0] = password[0] = ca[0] = '\0';
  if (selected != BrokerMode::kCloud || doc.containsKey("host")) {
    const char* addr = doc["host"];
    const char* secret = doc["password"];
    const char* root = doc["ca"];
    if (!LocalHost(addr) || !Password(secret) || !Certificate(root) ||
        !doc["port"].is<unsigned int>() || doc["port"].as<unsigned int>() == 0 ||
        doc["port"].as<unsigned int>() > 65535) return false;
    std::strcpy(host, addr);
    std::strcpy(password, secret);
    std::strcpy(ca, root);
    port = doc["port"].as<uint16_t>();
  }
  mode = selected;
  return true;
}

bool LocalBrokerProfile::IsFreshEnrollment(const char* raw, const char* device_id, uint32_t now, uint32_t previous) {
  if (!raw || !device_id || !now || std::strlen(raw) >= kMaxDocument) return false;
  DynamicJsonDocument doc(kMaxDocument + 512);
  if (deserializeJson(doc, raw) || std::strcmp(doc["type"] | "", "broker.enroll") ||
      std::strcmp(doc["device_id"] | "", device_id) || !doc["issued_at"].is<uint32_t>()) return false;
  const auto issued = doc["issued_at"].as<uint32_t>();
  return issued > previous && issued <= now && now - issued <= 120;
}

void LocalBrokerProfile::Load(StorageService* storage, const char* device_id) {
  mode = BrokerMode::kUnavailable;
  if (!storage) return;
  if (!storage->Exists(kProfile)) {
    if (!storage->Exists(kManaged)) mode = BrokerMode::kCloud;
    return;
  }
  std::unique_ptr<char[]> bytes(new char[kMaxDocument]);
  if (storage->ReadFile(kProfile, bytes.get(), kMaxDocument)) Decode(bytes.get(), device_id);
}

bool LocalBrokerProfile::Save(StorageService* storage, const char* raw, const char* device_id, bool allow_cloud) {
  std::unique_ptr<LocalBrokerProfile> check(new LocalBrokerProfile());
  if (!storage || !check->Decode(raw, device_id) || (check->mode == BrokerMode::kCloud && !allow_cloud)) return false;
  if (!storage->Exists(kManaged) && !storage->WriteFileAtomic(kManaged, "1")) return false;
  return storage->WriteFileAtomic(kProfile, raw);
}

bool LocalBrokerProfile::ChangeMode(StorageService* storage, const char* device_id, BrokerMode mode, uint32_t revision, bool keep_local) {
  if (!storage || !device_id || mode == BrokerMode::kUnavailable) return false;
  DynamicJsonDocument doc(kMaxDocument + 512);
  if (mode == BrokerMode::kCloud && !keep_local) {
    doc["v"] = 1;
    doc["device_id"] = device_id;
  } else {
    std::unique_ptr<char[]> bytes(new char[kMaxDocument]);
    if (!storage->ReadFile(kProfile, bytes.get(), kMaxDocument) ||
        deserializeJson(doc, static_cast<const char*>(bytes.get()))) return false;
  }
  doc["mode"] = ModeName(mode);
  if (revision) doc["revision"] = revision;
  std::string raw;
  serializeJson(doc, raw);
  return Save(storage, raw.c_str(), device_id, mode == BrokerMode::kCloud);
}

void BrokerSelection::SetMode(BrokerMode mode) {
  mode_ = mode;
  PreferLocal();
}

void BrokerSelection::LocalAttemptFailed(bool has_cloud_credentials, bool pump_active) {
  if (pump_active) return;
  if (mode_ == BrokerMode::kReliable && has_cloud_credentials &&
      ++local_failures_ >= kFailuresBeforeFallback) fallback_ = true;
}

void BrokerSelection::Connected() { local_failures_ = 0; }
void BrokerSelection::PreferLocal() { fallback_ = false; local_failures_ = 0; }
bool BrokerSelection::IsCloudFallback() const { return mode_ == BrokerMode::kReliable && fallback_; }
bool BrokerSelection::UsesLocal() const {
  return mode_ == BrokerMode::kAutonomous || (mode_ == BrokerMode::kReliable && !fallback_);
}

}
