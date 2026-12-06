package ru.growerhub.backend.mqtt.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import ru.growerhub.backend.sensor.contract.SensorStatus;

public record DeviceState(
        @JsonProperty("manual_watering") ManualWateringState manualWatering,
        @JsonProperty("fw_ver") String fwVer,
        @JsonProperty("hw_profile") String hardwareProfile,
        @JsonProperty("soil_moisture") Double soilMoisture,
        @JsonProperty("air_temperature") Double airTemperature,
        @JsonProperty("air_humidity") Double airHumidity,
        @JsonProperty("air") AirState air,
        @JsonProperty("soil") SoilState soil,
        @JsonProperty("light") RelayState light,
        @JsonProperty("pump") RelayState pump,
        @JsonProperty("scenarios") ScenariosState scenarios,
        @JsonProperty("broker_mode") String brokerMode,
        @JsonProperty("broker_route") String brokerRoute,
        @JsonProperty("broker_policy_revision") Long brokerPolicyRevision,
        @JsonProperty("broker_handoff") Boolean brokerHandoff
) {
    // Payload dlya bloka vozduha (DHT22).
    public record AirState(
            @JsonProperty("available") Boolean available,
            @JsonProperty("temperature") Double temperature,
            @JsonProperty("humidity") Double humidity,
            @JsonProperty("status") SensorStatus status
    ) {
    }

    // Payload dlya pochvennyh datchikov.
    public record SoilState(
            @JsonProperty("ports") List<SoilPort> ports
    ) {
    }

    // Obyavlenie odnogo porta pochvennogo datchika.
    public record SoilPort(
            @JsonProperty("port") Integer port,
            @JsonProperty("detected") Boolean detected,
            @JsonProperty("percent") Integer percent,
            @JsonProperty("status") SensorStatus status
    ) {
    }

    // Payload statusa rele.
    public record RelayState(
            @JsonProperty("status") String status
    ) {
    }

    // Payload dlya scenariya s flagom enabled.
    public record ScenarioState(
            @JsonProperty("enabled") Boolean enabled
    ) {
    }

    // Payload dlya vsekh scenariev.
    public record ScenariosState(
            @JsonProperty("water_time") ScenarioState waterTime,
            @JsonProperty("water_moisture") ScenarioState waterMoisture,
            @JsonProperty("light_schedule") ScenarioState lightSchedule
    ) {
    }
}
