/*
 * Chto v faile: realizaciya parsera komand MQTT i formirovaniya ack.
 * Rol v arhitekture: util.
 * Naznachenie: logika i vzaimodeistvie komponenta v sloe util.
 * Soderzhit: realizacii metodov i vspomogatelnye funkcii.
 */

#include "util/MqttCodec.h"

#include <cctype>
#include <cstdio>
#include <cstring>

namespace Util {

static const char* SkipWs(const char* ptr) {
  const char* current = ptr;
  while (current && *current && std::isspace(static_cast<unsigned char>(*current))) {
    ++current;
  }
  return current;
}

static bool HasJsonBraces(const char* json) {
  if (!json) {
    return false;
  }
  const char* left = std::strchr(json, '{');
  const char* right = std::strrchr(json, '}');
  return left && right && left < right;
}

static bool ExtractStringField(const char* json, const char* key, char* out, size_t out_size) {
  if (!json || !key || !out || out_size == 0) {
    return false;
  }
  char pattern[64];
  std::snprintf(pattern, sizeof(pattern), "\"%s\"", key);
  const char* key_pos = std::strstr(json, pattern);
  if (!key_pos) {
    return false;
  }
  const char* colon = std::strchr(key_pos + std::strlen(pattern), ':');
  if (!colon) {
    return false;
  }
  const char* value = SkipWs(colon + 1);
  if (!value || *value != '"') {
    return false;
  }
  ++value;
  const char* end = std::strchr(value, '"');
  if (!end) {
    return false;
  }
  size_t len = static_cast<size_t>(end - value);
  if (len >= out_size) {
    return false;
  }
  std::memcpy(out, value, len);
  out[len] = '\0';
  return true;
}

static bool ExtractUintField(const char* json, const char* key, uint32_t& out) {
  if (!json || !key) {
    return false;
  }
  char pattern[64];
  std::snprintf(pattern, sizeof(pattern), "\"%s\"", key);
  const char* key_pos = std::strstr(json, pattern);
  if (!key_pos) {
    return false;
  }
  const char* colon = std::strchr(key_pos + std::strlen(pattern), ':');
  if (!colon) {
    return false;
  }
  const char* value = SkipWs(colon + 1);
  if (!value || !std::isdigit(static_cast<unsigned char>(*value))) {
    return false;
  }
  uint32_t result = 0;
  if (*value == '0' && std::isdigit(static_cast<unsigned char>(value[1]))) return false;
  while (*value && std::isdigit(static_cast<unsigned char>(*value))) {
    const uint32_t digit = static_cast<uint32_t>(*value - '0');
    if (result > (UINT32_MAX - digit) / 10u) return false;
    result = result * 10 + digit;
    ++value;
  }
  value = SkipWs(value);
  if (!value || (*value != ',' && *value != '}')) return false;
  out = result;
  return true;
}

bool ParseCommand(const char* json, Command& out, ParseError& error) {
  out.type = CommandType::kUnknown;
  out.duration_s = 0;
  out.policy_revision = 0;
  out.broker_mode[0] = '\0';
  out.correlation_id[0] = '\0';
  out.ota_url[0] = '\0';
  out.firmware_version[0] = '\0';
  out.sha256[0] = '\0';
  error = ParseError::kNone;

  if (!HasJsonBraces(json)) {
    error = ParseError::kInvalidJson;
    return false;
  }

  ExtractStringField(json, "correlation_id", out.correlation_id, sizeof(out.correlation_id));

  char type_buf[32];
  if (!ExtractStringField(json, "type", type_buf, sizeof(type_buf))) {
    error = ParseError::kTypeMissing;
    return false;
  }

  if (std::strcmp(type_buf, "pump.start") == 0) {
    out.type = CommandType::kPumpStart;
    uint32_t duration_s = 0;
    if (!ExtractUintField(json, "duration_s", duration_s) || duration_s == 0) {
      error = ParseError::kDurationMissingOrInvalid;
      return false;
    }
    out.duration_s = duration_s;
    ExtractUintField(json, "standby_revision", out.policy_revision);
    return true;
  }

  if (std::strcmp(type_buf, "pump.stop") == 0) {
    out.type = CommandType::kPumpStop;
    return true;
  }

  if (std::strcmp(type_buf, "reboot") == 0) {
    out.type = CommandType::kReboot;
    return true;
  }

  if (std::strcmp(type_buf, "broker.policy") == 0) {
    out.type = CommandType::kBrokerPolicy;
    if (!out.correlation_id[0] || !ExtractUintField(json, "revision", out.policy_revision) ||
        !out.policy_revision || !ExtractStringField(json, "mode", out.broker_mode, sizeof(out.broker_mode)) ||
        (std::strcmp(out.broker_mode, "autonomous") && std::strcmp(out.broker_mode, "reliability") &&
         std::strcmp(out.broker_mode, "cloud"))) {
      error = ParseError::kInvalidJson;
      return false;
    }
    return true;
  }

  if (std::strcmp(type_buf, "ota") == 0) {
    out.type = CommandType::kOta;
    const bool has_url = ExtractStringField(json, "url", out.ota_url, sizeof(out.ota_url));
    const bool has_version = ExtractStringField(
        json, "version", out.firmware_version, sizeof(out.firmware_version));
    const bool has_sha = ExtractStringField(json, "sha256", out.sha256, sizeof(out.sha256));
    if (!has_url || !has_version || !has_sha || out.correlation_id[0] == '\0') {
      error = ParseError::kOtaFieldsMissingOrInvalid;
      return false;
    }
    const char* allowed_prefix = "https://growerhub.ru/firmware/";
    if (std::strncmp(out.ota_url, allowed_prefix, std::strlen(allowed_prefix)) != 0 ||
        std::strlen(out.sha256) != 64) {
      error = ParseError::kOtaFieldsMissingOrInvalid;
      return false;
    }
    for (size_t i = 0; i < 64; ++i) {
      if (!std::isxdigit(static_cast<unsigned char>(out.sha256[i]))) {
        error = ParseError::kOtaFieldsMissingOrInvalid;
        return false;
      }
    }
    return true;
  }

  error = ParseError::kUnsupportedCommand;
  return false;
}

const char* ParseErrorReason(ParseError error) {
  switch (error) {
    case ParseError::kInvalidJson:
      return "bad command format: invalid JSON";
    case ParseError::kTypeMissing:
      return "bad command format: type missing";
    case ParseError::kDurationMissingOrInvalid:
      return "bad command format: duration_s missing or invalid";
    case ParseError::kUnsupportedCommand:
      return "unsupported command type";
    case ParseError::kOtaFieldsMissingOrInvalid:
      return "bad command format: invalid ota fields";
    case ParseError::kNone:
    default:
      return "unknown";
  }
}

bool BuildAckStatus(const char* correlation_id, const char* result, const char* status,
                    char* out, size_t out_size) {
  if (!out || out_size == 0) {
    return false;
  }
  const char* corr = correlation_id ? correlation_id : "";
  const char* res = result ? result : "";
  const char* stat = status ? status : "";
  const int written = std::snprintf(out, out_size,
                                   "{\"correlation_id\":\"%s\",\"result\":\"%s\",\"status\":\"%s\"}",
                                   corr, res, stat);
  return written > 0 && static_cast<size_t>(written) < out_size;
}

bool BuildAckError(const char* correlation_id, const char* reason, char* out, size_t out_size) {
  if (!out || out_size == 0) {
    return false;
  }
  const char* corr = correlation_id ? correlation_id : "";
  const char* why = reason ? reason : "unknown error";
  const int written = std::snprintf(out, out_size,
                                   "{\"correlation_id\":\"%s\",\"result\":\"error\",\"reason\":\"%s\"}",
                                   corr, why);
  return written > 0 && static_cast<size_t>(written) < out_size;
}

bool BuildOtaAck(const char* correlation_id, const char* result, const char* status,
                 const char* version, const char* reason, char* out, size_t out_size) {
  if (!out || out_size == 0) {
    return false;
  }
  const char* corr = correlation_id ? correlation_id : "";
  const char* res = result ? result : "";
  const char* stat = status ? status : "";
  const char* ver = version ? version : "";
  int written = 0;
  if (reason && reason[0] != '\0') {
    written = std::snprintf(
        out,
        out_size,
        "{\"correlation_id\":\"%s\",\"result\":\"%s\",\"status\":\"%s\",\"version\":\"%s\",\"reason\":\"%s\"}",
        corr,
        res,
        stat,
        ver,
        reason);
  } else {
    written = std::snprintf(
        out,
        out_size,
        "{\"correlation_id\":\"%s\",\"result\":\"%s\",\"status\":\"%s\",\"version\":\"%s\"}",
        corr,
        res,
        stat,
        ver);
  }
  return written > 0 && static_cast<size_t>(written) < out_size;
}

}
