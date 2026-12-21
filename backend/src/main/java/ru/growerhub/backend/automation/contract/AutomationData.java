package ru.growerhub.backend.automation.contract;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import ru.growerhub.backend.pump.contract.PumpSessionData;

public final class AutomationData {
    private AutomationData() {
    }

    public static final String SCOPE_ROOM = "ROOM";
    public static final String SCOPE_BOX = "BOX";

    public static final String SOURCE_NATIVE_SENSOR = "NATIVE_SENSOR";
    public static final String SOURCE_NATIVE_PUMP = "NATIVE_PUMP";
    public static final String SOURCE_ZIGBEE_DEVICE = "ZIGBEE_DEVICE";

    public static final String ROLE_AC_SWITCH = "AC_SWITCH";
    public static final String ROLE_AIR_TEMPERATURE_SENSOR = "AIR_TEMPERATURE_SENSOR";
    public static final String ROLE_AIR_HUMIDITY_SENSOR = "AIR_HUMIDITY_SENSOR";
    public static final String ROLE_EXHAUST_SWITCH = "EXHAUST_SWITCH";
    public static final String ROLE_LIGHT_SWITCH = "LIGHT_SWITCH";
    public static final String ROLE_LEAK_SENSOR = "LEAK_SENSOR";
    public static final String ROLE_SOIL_MOISTURE_SENSOR = "SOIL_MOISTURE_SENSOR";
    public static final String ROLE_WATER_PUMP = "WATER_PUMP";

    public static final String SCENARIO_ROOM_CLIMATE = "ROOM_CLIMATE";
    public static final String SCENARIO_BOX_CLIMATE = "BOX_CLIMATE";
    public static final String EXHAUST_MODE_COMBINED = "temperature_and_humidity";
    public static final String SCENARIO_LIGHT_SCHEDULE = "LIGHT_SCHEDULE";
    public static final String SCENARIO_WATERING = "WATERING";

    public record Overview(
            @JsonProperty("rooms") List<Room> rooms,
            @JsonProperty("resource_catalog") ResourceCatalog resourceCatalog,
            @JsonProperty("last_actions") List<ActionLog> lastActions,
            @JsonProperty("settings") Settings settings
    ) {
    }

    public record FarmOverview(
            @JsonProperty("farm") Farm farm,
            @JsonProperty("resource_catalog") ResourceCatalog resourceCatalog,
            @JsonProperty("last_actions") List<ActionLog> lastActions,
            @JsonProperty("settings") Settings settings
    ) {
    }

    public record FarmsOverview(
            @JsonProperty("farms") List<UserFarm> farms,
            @JsonProperty("resource_catalog") ResourceCatalog resourceCatalog,
            @JsonProperty("last_actions") List<ActionLog> lastActions,
            @JsonProperty("settings") Settings settings
    ) {
    }

    public record UserFarm(
            @JsonProperty("id") Integer id,
            @JsonProperty("name") String name,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("weather_location") WeatherForecastData.Location weatherLocation,
            @JsonProperty("slots") List<ResourceBinding> slots,
            @JsonProperty("scenarios") List<ScenarioConfig> scenarios,
            @JsonProperty("states") List<ScenarioState> states,
            @JsonProperty("greenhouses") List<Greenhouse> greenhouses,
            @JsonProperty("last_actions") List<ActionLog> lastActions,
            @JsonProperty("created_at") LocalDateTime createdAt,
            @JsonProperty("updated_at") LocalDateTime updatedAt
    ) {
    }

    public record Greenhouse(
            @JsonProperty("id") Integer id,
            @JsonProperty("farm_id") Integer farmId,
            @JsonProperty("name") String name,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("plants") List<BoxPlant> plants,
            @JsonProperty("slots") List<ResourceBinding> slots,
            @JsonProperty("scenarios") List<ScenarioConfig> scenarios,
            @JsonProperty("states") List<ScenarioState> states,
            @JsonProperty("readiness") Map<String, Readiness> readiness,
            @JsonProperty("last_actions") List<ActionLog> lastActions,
            @JsonProperty("created_at") LocalDateTime createdAt,
            @JsonProperty("updated_at") LocalDateTime updatedAt
    ) {
    }

    public record Farm(
            @JsonProperty("id") Integer id,
            @JsonProperty("name") String name,
            @JsonProperty("zones") List<Zone> zones,
            @JsonProperty("created_at") LocalDateTime createdAt,
            @JsonProperty("updated_at") LocalDateTime updatedAt
    ) {
    }

    public record Zone(
            @JsonProperty("id") Integer id,
            @JsonProperty("name") String name,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("plants") List<BoxPlant> plants,
            @JsonProperty("slots") List<ResourceBinding> slots,
            @JsonProperty("scenarios") List<ScenarioConfig> scenarios,
            @JsonProperty("states") List<ScenarioState> states,
            @JsonProperty("readiness") Map<String, Readiness> readiness,
            @JsonProperty("last_actions") List<ActionLog> lastActions,
            @JsonProperty("created_at") LocalDateTime createdAt,
            @JsonProperty("updated_at") LocalDateTime updatedAt
    ) {
    }

    public record ZoneReference(
            @JsonProperty("id") Integer id,
            @JsonProperty("name") String name,
            @JsonProperty("farm_id") Integer farmId,
            @JsonProperty("farm_name") String farmName
    ) {
    }

    public record ProductAnalyticsSnapshot(
            Set<Integer> usersWithZone,
            Set<Integer> usersWithAutomation,
            long zonesCreated,
            long automationsEnabled
    ) {
        public ProductAnalyticsSnapshot {
            usersWithZone = Set.copyOf(usersWithZone);
            usersWithAutomation = Set.copyOf(usersWithAutomation);
        }
    }

    public record Settings(
            @JsonProperty("timezone") String timezone,
            @JsonProperty("stale_sensor_minutes") int staleSensorMinutes,
            @JsonProperty("manual_override_minutes") int manualOverrideMinutes,
            @JsonProperty("resource_offline_minutes") int resourceOfflineMinutes
    ) {
    }

    public record Room(
            @JsonProperty("id") Integer id,
            @JsonProperty("name") String name,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("resources") List<ResourceBinding> resources,
            @JsonProperty("scenarios") List<ScenarioConfig> scenarios,
            @JsonProperty("states") List<ScenarioState> states,
            @JsonProperty("boxes") List<Box> boxes,
            @JsonProperty("last_actions") List<ActionLog> lastActions,
            @JsonProperty("created_at") LocalDateTime createdAt,
            @JsonProperty("updated_at") LocalDateTime updatedAt
    ) {
    }

    public record Box(
            @JsonProperty("id") Integer id,
            @JsonProperty("room_id") Integer roomId,
            @JsonProperty("name") String name,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("plants") List<BoxPlant> plants,
            @JsonProperty("resources") List<ResourceBinding> resources,
            @JsonProperty("scenarios") List<ScenarioConfig> scenarios,
            @JsonProperty("states") List<ScenarioState> states,
            @JsonProperty("last_actions") List<ActionLog> lastActions,
            @JsonProperty("readiness") Map<String, Readiness> readiness,
            @JsonProperty("created_at") LocalDateTime createdAt,
            @JsonProperty("updated_at") LocalDateTime updatedAt
    ) {
    }

    public record BoxPlant(
            @JsonProperty("id") Integer id,
            @JsonProperty("name") String name,
            @JsonProperty("owner_email") String ownerEmail,
            @JsonProperty("owner_username") String ownerUsername,
            @JsonProperty("owner_id") Integer ownerId,
            @JsonProperty("rate_ml_per_hour") Integer rateMlPerHour
    ) {
    }

    public record Plant(
            @JsonProperty("id") Integer id,
            @JsonProperty("name") String name,
            @JsonProperty("owner_email") String ownerEmail,
            @JsonProperty("owner_username") String ownerUsername,
            @JsonProperty("owner_id") Integer ownerId
    ) {
    }

    public record ResourceBinding(
            @JsonProperty("id") Integer id,
            @JsonProperty("scope_type") String scopeType,
            @JsonProperty("scope_id") Integer scopeId,
            @JsonProperty("role") String role,
            @JsonProperty("source_type") String sourceType,
            @JsonProperty("native_sensor_id") Integer nativeSensorId,
            @JsonProperty("native_pump_id") Integer nativePumpId,
            @JsonProperty("zigbee_coordinator_id") UUID zigbeeCoordinatorId,
            @JsonProperty("zigbee_ieee_address") String zigbeeIeeeAddress,
            @JsonProperty("zigbee_property") String zigbeeProperty,
            @JsonProperty("command_property") String commandProperty,
            @JsonProperty("on_value") String onValue,
            @JsonProperty("off_value") String offValue,
            @JsonProperty("current_value") Object currentValue,
            @JsonProperty("last_seen_at") LocalDateTime lastSeenAt,
            @JsonProperty("connection_status") String connectionStatus,
            @JsonProperty("connection_message") String connectionMessage,
            @JsonProperty("label") String label,
            @JsonProperty("ready") boolean ready,
            @JsonProperty("reason") String reason
    ) {
    }

    public record SensorHistory(Integer resourceId, String name, String role, String unit,
            LocalDateTime from, LocalDateTime until, List<ResourceStatisticsPoint> points) {}

    public record ResourceStatistics(
            @JsonProperty("chart_kind") String chartKind,
            @JsonProperty("chart_unit") String chartUnit,
            @JsonProperty("points") List<ResourceStatisticsPoint> points,
            @JsonProperty("energy_supported") boolean energySupported,
            @JsonProperty("daily") List<DailyResourceStatistics> daily
    ) {
    }

    public record ResourceStatisticsPoint(
            @JsonProperty("ts") LocalDateTime ts,
            @JsonProperty("value") Double value,
            @JsonProperty("raw_value") String rawValue
    ) {
    }

    public record DailyResourceStatistics(
            @JsonProperty("date") LocalDate date,
            @JsonProperty("on_duration_seconds") Long onDurationSeconds,
            @JsonProperty("energy_kwh") Double energyKwh,
            @JsonProperty("partial") boolean partial
    ) {
    }

    public record ScenarioConfig(
            @JsonProperty("id") Integer id,
            @JsonProperty("scope_type") String scopeType,
            @JsonProperty("scope_id") Integer scopeId,
            @JsonProperty("scenario_type") String scenarioType,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("config") Map<String, Object> config,
            @JsonProperty("readiness") Readiness readiness,
            @JsonProperty("created_at") LocalDateTime createdAt,
            @JsonProperty("updated_at") LocalDateTime updatedAt
    ) {
    }

    public record ScenarioState(
            @JsonProperty("id") Integer id,
            @JsonProperty("scope_type") String scopeType,
            @JsonProperty("scope_id") Integer scopeId,
            @JsonProperty("scenario_type") String scenarioType,
            @JsonProperty("status") String status,
            @JsonProperty("unavailable_reason") String unavailableReason,
            @JsonProperty("last_evaluated_at") LocalDateTime lastEvaluatedAt,
            @JsonProperty("last_action_at") LocalDateTime lastActionAt,
            @JsonProperty("ac_request_active") boolean acRequestActive,
            @JsonProperty("ac_control_status") String acControlStatus,
            @JsonProperty("ac_next_transition_at") LocalDateTime acNextTransitionAt,
            @JsonProperty("manual_pause_until") LocalDateTime manualPauseUntil,
            @JsonProperty("runtime") Map<String, Object> runtime,
            @JsonProperty("updated_at") LocalDateTime updatedAt
    ) {
    }

    public record Readiness(
            @JsonProperty("ready") boolean ready,
            @JsonProperty("reason") String reason,
            @JsonProperty("required_roles") List<String> requiredRoles,
            @JsonProperty("outputs") Map<String, Readiness> outputs
    ) {
        public Readiness(boolean ready, String reason, List<String> requiredRoles) { this(ready, reason, requiredRoles, Map.of()); }
    }

    public record ActionLog(
            @JsonProperty("id") Integer id,
            @JsonProperty("scope_type") String scopeType,
            @JsonProperty("scope_id") Integer scopeId,
            @JsonProperty("scenario_type") String scenarioType,
            @JsonProperty("resource_binding_id") Integer resourceBindingId,
            @JsonProperty("action") String action,
            @JsonProperty("reason") String reason,
            @JsonProperty("result") String result,
            @JsonProperty("duration_s") Integer durationS,
            @JsonProperty("created_at") LocalDateTime createdAt
    ) {
    }

    public record ResourceCatalog(
            @JsonProperty("plants") List<Plant> plants,
            @JsonProperty("native_devices") List<NativeDevice> nativeDevices,
            @JsonProperty("zigbee_devices") List<ZigbeeDevice> zigbeeDevices
    ) {
    }

    public record NativeDevice(
            @JsonProperty("id") Integer id,
            @JsonProperty("device_id") String deviceId,
            @JsonProperty("name") String name,
            @JsonProperty("is_online") Boolean isOnline,
            @JsonProperty("last_seen_at") LocalDateTime lastSeenAt,
            @JsonProperty("sensors") List<NativeSensor> sensors,
            @JsonProperty("pumps") List<NativePump> pumps
    ) {
    }

    public record NativeSensor(
            @JsonProperty("id") Integer id,
            @JsonProperty("device_id") Integer deviceId,
            @JsonProperty("type") String type,
            @JsonProperty("channel") Integer channel,
            @JsonProperty("label") String label,
            @JsonProperty("status") String status,
            @JsonProperty("last_value") Double lastValue,
            @JsonProperty("last_ts") LocalDateTime lastTs,
            @JsonProperty("last_seen_at") LocalDateTime lastSeenAt
    ) {
    }

    public record NativePump(
            @JsonProperty("id") Integer id,
            @JsonProperty("device_id") Integer deviceId,
            @JsonProperty("channel") Integer channel,
            @JsonProperty("label") String label,
            @JsonProperty("is_running") Boolean isRunning,
            @JsonProperty("is_online") Boolean isOnline,
            @JsonProperty("last_seen_at") LocalDateTime lastSeenAt
    ) {
    }

    public record ZigbeeDevice(
            @JsonProperty("coordinator_id") UUID coordinatorId,
            @JsonProperty("coordinator_name") String coordinatorName,
            @JsonProperty("ieee_address") String ieeeAddress,
            @JsonProperty("friendly_name") String friendlyName,
            @JsonProperty("type") String type,
            @JsonProperty("image_url") String imageUrl,
            @JsonProperty("definition") Object definition,
            @JsonProperty("metrics") List<ZigbeeFeature> metrics,
            @JsonProperty("controls") List<ZigbeeFeature> controls,
            @JsonProperty("availability") String availability,
            @JsonProperty("last_state_at") LocalDateTime lastStateAt,
            @JsonProperty("watering") List<ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Capability> watering,
            @JsonProperty("water_meter") boolean waterMeter
    ) {
    }

    public record ZigbeeFeature(
            @JsonProperty("type") String type,
            @JsonProperty("property") String property,
            @JsonProperty("label") String label,
            @JsonProperty("unit") String unit,
            @JsonProperty("access") Integer access,
            @JsonProperty("value") Object value,
            @JsonProperty("value_on") Object valueOn,
            @JsonProperty("value_off") Object valueOff
    ) {
    }

    public record SaveRoomRequest(
            @JsonProperty("name") String name,
            @JsonProperty("enabled") Boolean enabled
    ) {
    }

    public record SaveFarmRequest(
            @JsonProperty("name") String name
    ) {
    }

    public record SaveZoneSlotsRequest(
            @JsonProperty("slots") List<ResourceBindingRequest> slots,
            @JsonProperty("reassign") Boolean reassign
    ) {
    }

    public record SlotChange(String scopeType, Integer scopeId, ResourceBindingRequest slot, Boolean reassign) {}
    public record SlotPlacement(Integer bindingId, String scopeType, Integer scopeId, String scopeName,
            String farmName, String role) {}
    public record SlotCandidate(String label, ResourceBindingRequest slot, List<SlotPlacement> placements) {}
    public record SlotOptions(String scopeType, Integer scopeId, String scopeName, String farmName,
            List<String> roles, String role, List<SlotCandidate> candidates) {}
    public record SlotPreview(String scopeType, Integer scopeId, String scopeName, String farmName,
            String role, String beforeLabel, String afterLabel, List<SlotPlacement> movedFrom, String fingerprint) {}

    public record SaveBoxRequest(
            @JsonProperty("name") String name,
            @JsonProperty("enabled") Boolean enabled
    ) {
    }

    public record SaveGreenhouseRequest(
            @JsonProperty("farm_id") Integer farmId,
            @JsonProperty("name") String name,
            @JsonProperty("enabled") Boolean enabled
    ) {
    }

    public record SavePlantsRequest(
            @JsonProperty("items") List<BoxPlantRequest> items,
            @JsonProperty("plant_ids") List<Integer> plantIds
    ) {
    }

    public record BoxPlantRequest(
            @JsonProperty("plant_id") Integer plantId,
            @JsonProperty("rate_ml_per_hour") Integer rateMlPerHour
    ) {
    }

    public record UpdateWateringRateRequest(
            @JsonProperty("rate_ml_per_hour") Integer rateMlPerHour
    ) {
    }

    public record ManualWateringOverview(
            @JsonProperty("defaults") PumpSessionData.Defaults defaults,
            @JsonProperty("pumps") List<ManualWateringPump> pumps
    ) {
    }

    public record ManualWateringPump(
            @JsonProperty("id") Integer id,
            @JsonProperty("device_id") Integer deviceId,
            @JsonProperty("device_key") String deviceKey,
            @JsonProperty("channel") Integer channel,
            @JsonProperty("label") String label,
            @JsonProperty("is_online") Boolean isOnline,
            @JsonProperty("is_running") Boolean isRunning,
            @JsonProperty("capabilities") ManualWateringCapabilities capabilities,
            @JsonProperty("boxes") List<ManualWateringBox> boxes,
            @JsonProperty("current_session") PumpSessionData.View currentSession,
            @JsonProperty("resource_binding_id") Integer resourceBindingId,
            @JsonProperty("executor_key") String executorKey
    ) {
        public ManualWateringPump(Integer id, Integer deviceId, String deviceKey, Integer channel, String label,
                Boolean isOnline, Boolean isRunning, ManualWateringCapabilities capabilities,
                List<ManualWateringBox> boxes, PumpSessionData.View currentSession) {
            this(id, deviceId, deviceKey, channel, label, isOnline, isRunning, capabilities, boxes, currentSession, null, "native:" + id);
        }
    }

    public record ManualWateringCapabilities(
            @JsonProperty("can_start") boolean canStart,
            @JsonProperty("start_block_reasons") List<String> startBlockReasons,
            @JsonProperty("timed") boolean timed,
            @JsonProperty("until_leak") boolean untilLeak,
            @JsonProperty("can_stop") boolean canStop,
            @JsonProperty("pulse") boolean pulse,
            @JsonProperty("max_duration_s") Integer maxDurationS
    ) {
        public ManualWateringCapabilities(boolean canStart, List<String> reasons, boolean timed, boolean untilLeak, boolean canStop) {
            this(canStart, reasons, timed, untilLeak, canStop, true, null);
        }
    }

    public record ManualWateringBox(
            @JsonProperty("id") Integer id,
            @JsonProperty("name") String name,
            @JsonProperty("room_id") Integer roomId,
            @JsonProperty("room_name") String roomName,
            @JsonProperty("enabled") boolean enabled,
            @JsonProperty("plants") List<BoxPlant> plants,
            @JsonProperty("leak_sensors") List<PumpSessionData.LeakTarget> leakSensors
    ) {
    }

    public record ManualWateringStartRequest(
            @JsonProperty("mode") String mode,
            @JsonProperty("duration_s") Integer durationS,
            @JsonProperty("max_active_duration_s") Integer maxActiveDurationS,
            @JsonProperty("pulse_enabled") Boolean pulseEnabled,
            @JsonProperty("pulse_run_s") Integer pulseRunS,
            @JsonProperty("pulse_pause_s") Integer pulsePauseS
    ) {
    }

    public record UserManualWateringStartRequest(
            @JsonProperty("duration_s") Integer durationS,
            @JsonProperty("water_volume_l") Double waterVolumeL,
            @JsonProperty("ph") Double ph,
            @JsonProperty("fertilizers_per_liter") String fertilizersPerLiter
    ) {
    }

    public record SaveResourcesRequest(@JsonProperty("resources") List<ResourceBindingRequest> resources) {
    }

    public record ResourceBindingRequest(
            @JsonProperty("role") String role,
            @JsonProperty("source_type") String sourceType,
            @JsonProperty("native_sensor_id") Integer nativeSensorId,
            @JsonProperty("native_pump_id") Integer nativePumpId,
            @JsonProperty("zigbee_coordinator_id") UUID zigbeeCoordinatorId,
            @JsonProperty("zigbee_ieee_address") String zigbeeIeeeAddress,
            @JsonProperty("zigbee_property") String zigbeeProperty,
            @JsonProperty("command_property") String commandProperty,
            @JsonProperty("on_value") String onValue,
            @JsonProperty("off_value") String offValue
    ) {
    }

    public record SaveScenariosRequest(@JsonProperty("scenarios") List<ScenarioConfigRequest> scenarios) {
    }

    public record SetScenariosEnabledRequest(@JsonProperty("enabled") Boolean enabled) {
    }

    public record ScenarioConfigRequest(
            @JsonProperty("scenario_type") String scenarioType,
            @JsonProperty("enabled") Boolean enabled,
            @JsonProperty("config") Map<String, Object> config
    ) {
    }
}
