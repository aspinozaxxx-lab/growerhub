package ru.growerhub.backend.device;

import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import ru.growerhub.backend.IntegrationTestBase;
import ru.growerhub.backend.device.contract.DeviceShadowState;
import ru.growerhub.backend.device.engine.DeviceIngestionService;
import ru.growerhub.backend.sensor.jpa.SensorEntity;
import ru.growerhub.backend.sensor.SensorFacade;
import ru.growerhub.backend.sensor.jpa.SensorReadingRepository;
import ru.growerhub.backend.sensor.jpa.SensorRepository;
import ru.growerhub.backend.sensor.contract.SensorStatus;
import ru.growerhub.backend.sensor.contract.SensorType;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DeviceIngestionServiceIntegrationTest extends IntegrationTestBase {

    @Autowired
    private DeviceIngestionService deviceIngestionService;

    @Autowired
    private SensorFacade sensorFacade;

    @Autowired
    private SensorRepository sensorRepository;

    @Autowired
    private SensorReadingRepository sensorReadingRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM sensor_readings");
        jdbcTemplate.update("DELETE FROM sensors");
        jdbcTemplate.update("DELETE FROM device_service_events");
        jdbcTemplate.update("DELETE FROM device_state_last");
        jdbcTemplate.update("DELETE FROM devices");
    }

    @Test
    void handleStatePersistsSensorReadings() {
        LocalDateTime now = LocalDateTime.of(2024, 1, 1, 12, 0);
        DeviceShadowState state = new DeviceShadowState(null, null, 10.0, 20.0, 30.0, null, null, null, null, null);

        sensorFacade.recordMeasurements("device-1", deviceIngestionService.handleState("device-1", state, now), now);

        Assertions.assertEquals(3, sensorRepository.count());
        Assertions.assertEquals(3, sensorReadingRepository.count());

        List<SensorEntity> sensors = sensorRepository.findAll();
        Assertions.assertTrue(sensors.stream().anyMatch(sensor -> sensor.getType() == SensorType.SOIL_MOISTURE));
        Assertions.assertTrue(sensors.stream().anyMatch(sensor -> sensor.getType() == SensorType.AIR_TEMPERATURE));
        Assertions.assertTrue(sensors.stream().anyMatch(sensor -> sensor.getType() == SensorType.AIR_HUMIDITY));
    }

    @Autowired private DeviceFacade deviceFacade;
    @Autowired private ru.growerhub.backend.user.UserFacade users;
    @Autowired private com.fasterxml.jackson.databind.ObjectMapper json;

    @Test
    void homeReadingIsOwnedAndRetainsItsOriginalTimestampOnRetry() {
        String key = "grovika-home-sample";
        var owner = users.createUser("measured-" + java.util.UUID.randomUUID() + "@example.invalid", "owner", "user", "test-password");
        var at = LocalDateTime.of(2026, 4, 1, 12, 0);
        deviceIngestionService.ensureDeviceExists(key,at.minusMinutes(2));
        jdbcTemplate.update("UPDATE devices SET user_id=? WHERE device_id=?",owner.id(),key);
        var sample = new ru.growerhub.backend.common.contract.FarmReading("gh/dev/" + key,null,at,
                json.createObjectNode().put("air_temperature",23.5).put("broker_route","local"),null);
        deviceFacade.receiveFarmReading(key,owner.id()+1,sample);
        Assertions.assertEquals(0,sensorReadingRepository.count());
        deviceFacade.receiveFarmReading(key,owner.id(),sample);
        deviceFacade.receiveFarmReading(key,owner.id(),sample);
        deviceFacade.receiveFarmReading(key,owner.id(),new ru.growerhub.backend.common.contract.FarmReading(
                sample.route(),null,at.minusSeconds(1),json.createObjectNode().put("air_temperature",13),null));
        Assertions.assertEquals(1,sensorReadingRepository.count());
        Assertions.assertEquals(at,deviceFacade.farmReading(key,owner.id()).observedAt());
        Assertions.assertEquals(23.5,deviceFacade.getShadowState(key).airTemperature());
    }

    @Test
    void handleStateSkipsSensorReadingsWhenEmpty() {
        LocalDateTime now = LocalDateTime.of(2024, 1, 1, 12, 0);
        DeviceShadowState state = new DeviceShadowState(null, null, null, null, null, null, null, null, null, null);

        sensorFacade.recordMeasurements("device-2", deviceIngestionService.handleState("device-2", state, now), now);

        Assertions.assertEquals(0, sensorReadingRepository.count());
    }

    @Test
    void handleStatePersistsV2SensorReadings() {
        LocalDateTime now = LocalDateTime.of(2025, 1, 1, 12, 0);
        DeviceShadowState.AirState air = new DeviceShadowState.AirState(true, 21.5, 50.0, SensorStatus.OK);
        DeviceShadowState.SoilPort port0 = new DeviceShadowState.SoilPort(0, true, 40, SensorStatus.OK);
        DeviceShadowState.SoilPort port1 = new DeviceShadowState.SoilPort(1, false, 70, SensorStatus.DISCONNECTED);
        DeviceShadowState.SoilState soil = new DeviceShadowState.SoilState(List.of(port0, port1));
        DeviceShadowState state = new DeviceShadowState(null, null, null, null, null, air, soil, null, null, null);

        sensorFacade.recordMeasurements("device-3", deviceIngestionService.handleState("device-3", state, now), now);

        Assertions.assertEquals(4, sensorRepository.count());
        Assertions.assertEquals(4, sensorReadingRepository.count());
    }

    @Test
    void handleStateIgnoresLegacySecondGrovikaSoilPort() {
        LocalDateTime now = LocalDateTime.of(2026, 8, 2, 12, 0);
        DeviceShadowState.SoilPort port0 = new DeviceShadowState.SoilPort(0, true, 40, SensorStatus.OK);
        DeviceShadowState.SoilPort port1 = new DeviceShadowState.SoilPort(1, false, null, SensorStatus.DISCONNECTED);
        DeviceShadowState.SoilState soil = new DeviceShadowState.SoilState(List.of(port0, port1));
        DeviceShadowState state = new DeviceShadowState(null, null, null, null, null, null, soil, null, null, null);

        sensorFacade.recordMeasurements(
                "GROVIKA_A1B2C3",
                deviceIngestionService.handleState("GROVIKA_A1B2C3", state, now),
                now
        );

        List<SensorEntity> sensors = sensorRepository.findAll();
        Assertions.assertEquals(1, sensors.size());
        Assertions.assertEquals(SensorType.SOIL_MOISTURE, sensors.get(0).getType());
        Assertions.assertEquals(0, sensors.get(0).getChannel());
    }

    @Test
    void handleStateStoresStatusesWithoutNumericValues() {
        LocalDateTime now = LocalDateTime.of(2025, 1, 1, 13, 0);
        DeviceShadowState.AirState air = new DeviceShadowState.AirState(false, null, null, SensorStatus.ERROR);
        DeviceShadowState.SoilPort port0 = new DeviceShadowState.SoilPort(0, false, null, SensorStatus.DISCONNECTED);
        DeviceShadowState.SoilState soil = new DeviceShadowState.SoilState(List.of(port0));
        DeviceShadowState state = new DeviceShadowState(null, null, null, null, null, air, soil, null, null, null);

        sensorFacade.recordMeasurements("device-4", deviceIngestionService.handleState("device-4", state, now), now);

        Assertions.assertEquals(3, sensorRepository.count());
        Assertions.assertEquals(0, sensorReadingRepository.count());

        List<SensorEntity> sensors = sensorRepository.findAll();
        Assertions.assertTrue(sensors.stream().anyMatch(sensor -> sensor.getType() == SensorType.AIR_TEMPERATURE
                && sensor.getStatus() == SensorStatus.ERROR));
        Assertions.assertTrue(sensors.stream().anyMatch(sensor -> sensor.getType() == SensorType.AIR_HUMIDITY
                && sensor.getStatus() == SensorStatus.ERROR));
        Assertions.assertTrue(sensors.stream().anyMatch(sensor -> sensor.getType() == SensorType.SOIL_MOISTURE
                && sensor.getChannel() == 0
                && sensor.getStatus() == SensorStatus.DISCONNECTED));
    }
}
