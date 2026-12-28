package ru.growerhub.backend.api;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.ArrayList;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import ru.growerhub.backend.IntegrationTestBase;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.automation.contract.AutomationData.*;
import ru.growerhub.backend.automation.contract.ControlData;
import ru.growerhub.backend.automation.contract.RuleData.*;
import ru.growerhub.backend.automation.engine.AutomationWorker;
import ru.growerhub.backend.automation.engine.ControlWorker;
import ru.growerhub.backend.automation.engine.RuleWorker;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.demo.DemoFacade;
import ru.growerhub.backend.demo.engine.DemoWorker;
import ru.growerhub.backend.mqtt.MqttPublisher;
import ru.growerhub.backend.zigbee.ZigbeeFacade;

@SpringBootTest(properties = {
        "MQTT_HOST=", "demo.enabled=true", "demo.history-days=1", "demo.history-step-minutes=360",
        "demo.max-guest-spaces=100", "demo.max-active-spaces=100", "demo.max-creates-per-hour=100",
        "assistant.hmac-secret=shared-ventilation-test-signing-secret-32",
        "spring.datasource.url=jdbc:h2:mem:rule_priority;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RulePriorityIntegrationTest extends IntegrationTestBase {
    private static final Instant START = Instant.parse("2026-10-22T09:00:00Z");
    @Autowired DemoFacade demo;
    @Autowired AutomationFacade automation;
    @Autowired ZigbeeFacade zigbee;
    @Autowired ru.growerhub.backend.device.DeviceFacade nativeDevices;
    @Autowired ru.growerhub.backend.advisor.engine.AssistantTools assistant;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired TestClock clock;
    @MockBean MqttPublisher mqtt;
    @MockBean RuleWorker ruleWorker;
    @MockBean ControlWorker controlWorker;
    @MockBean DemoWorker demoWorker;
    @MockBean AutomationWorker automationWorker;
    AuthenticatedUser owner;
    Greenhouse zone;
    ResourceBinding source;
    ResourceBinding target;
    List<Object> fanCommands = new ArrayList<>();
    Instant lastClimateFact = START;

    static class TestClock extends Clock {
        Instant value = START;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return value; }
    }

    @org.springframework.boot.test.context.TestConfiguration
    static class TimeConfig {
        @Bean @Primary TestClock rulePriorityClock() { return new TestClock(); }
    }

    @BeforeEach void prepareDemo() {
        clock.value = START;
        jdbc.update("MERGE INTO demo_capacity (id) KEY(id) VALUES (1)");
        var space = demo.createGuest("ru", "Europe/Moscow", "rule-priority-" + UUID.randomUUID());
        owner = new AuthenticatedUser(space.dataUserId(), "demo");
        var farm = automation.getFarmsOverview(owner).farms().getFirst();
        zone = farm.greenhouses().getFirst();
        source = zone.slots().stream().filter(s -> "LIGHT_SWITCH".equals(s.role())).findFirst().orElseThrow();
        target = zone.slots().stream().filter(s -> "EXHAUST_SWITCH".equals(s.role())).findFirst().orElseThrow();
        automation.setUserScenariosEnabled(owner, new SetScenariosEnabledRequest(false));
        setFact(source, "ON");
        setFact(target, "OFF");
        driveControls();
        clearInvocations(mqtt);
        fanCommands.clear();
    }

    @Test void prioritiesRestorePreviousDemandManualWinsAndHoldEndDoesNotForceOff() {
        setFact(target, "ON");
        var low = automation.saveRule(null, new Save(null, true, hold("Обычный обдув", "ON", 180, 20, interval(), null)), owner);
        var high = automation.saveRule(null, new Save(null, true, hold("Тихий час", "OFF", 60, 80, interval(), null)), owner);
        startRules();
        driveControls();
        var highState = automation.getControl(target.id(), owner);
        assertThat(highState.sourceName()).contains("Тихий час");
        assertThat(highState.desiredValue()).isEqualTo("OFF");
        assertThat(highState.actualConfirmed()).isTrue();
        assertThat(highState.demands()).filteredOn(d -> "rule".equals(d.sourceType())).hasSize(2);
        var highEnd = highState.expiresAt();

        clock.value = START.plusSeconds(2);
        automation.setManualControl(target.id(), new ControlData.Manual(UUID.randomUUID(), "ON", 30), owner);
        driveControls();
        var manual = automation.getControl(target.id(), owner);
        assertThat(manual.priority()).isEqualTo(200);
        assertThat(manual.desiredValue()).isEqualTo("ON");
        var manualDemand = manual.demands().stream().filter(d -> d.priority() == 200).findFirst().orElseThrow();
        automation.releaseManualControl(target.id(), manualDemand.id(), manualDemand.revision(), owner);
        driveControls();
        assertThat(automation.getControl(target.id(), owner).sourceName()).contains("Тихий час");
        assertThat(automation.getControl(target.id(), owner).expiresAt()).isEqualTo(highEnd);

        clock.value = highEnd.toInstant(ZoneOffset.UTC).plusSeconds(1);
        driveControls();
        var restored = automation.getControl(target.id(), owner);
        assertThat(restored.sourceName()).contains("Обычный обдув");
        assertThat(restored.desiredValue()).isEqualTo("ON");
        assertThat(restored.actualConfirmed()).isTrue();
        var lowEnd = restored.expiresAt();
        clock.value = restored.confirmedAt().toInstant(ZoneOffset.UTC).plusSeconds(31);
        driveControls();
        assertThat(automation.getControl(target.id(), owner).expiresAt()).isEqualTo(lowEnd);
        assertThat(automation.getControl(target.id(), owner).sourceName()).contains("Обычный обдув");
        clock.value = lowEnd.toInstant(ZoneOffset.UTC).plusSeconds(1);
        driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).noneMatch(d -> !java.util.Set.of("baseline", "emergency").contains(d.sourceType()));
        assertThat(current(target)).isEqualTo("OFF");
        assertThat(automation.ruleHistory(low.id(), owner)).hasSize(1);
        assertThat(automation.ruleHistory(high.id(), owner)).hasSize(1);
        verifyNoInteractions(mqtt);
    }

    @Test void holdCoexistsWithClimateAndReturnsChannelToItsCurrentBaseline() {
        var configs = automation.getFarmsOverview(owner).farms().getFirst().greenhouses().stream()
                .filter(g -> g.id().equals(zone.id())).findFirst().orElseThrow().scenarios();
        automation.replaceGreenhouseScenarios(owner, zone.id(), new SaveScenariosRequest(configs.stream()
                .map(c -> new ScenarioConfigRequest(c.scenarioType(), "BOX_CLIMATE".equals(c.scenarioType()), c.config())).toList()));
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        var baseline = automation.getControl(target.id(), owner);
        assertThat(baseline.sourceType()).isEqualTo("scenario");
        assertThat(baseline.desiredValue()).isEqualTo("OFF");

        var definition = hold("Короткое проветривание", "ON", 20, 50, interval(), null);
        assertThat(automation.previewRule(null, definition, owner).conflicts()).isEmpty();
        automation.saveRule(null, new Save(null, true, definition), owner);
        startRules();
        driveControls();
        var holding = automation.getControl(target.id(), owner);
        assertThat(holding.sourceType()).isEqualTo("rule");
        assertThat(holding.actualValue()).isEqualTo("ON");

        clock.value = holding.expiresAt().toInstant(ZoneOffset.UTC).plusSeconds(1);
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        var restored = automation.getControl(target.id(), owner);
        assertThat(restored.sourceType()).isEqualTo("scenario");
        assertThat(restored.desiredValue()).isEqualTo("OFF");
        assertThat(restored.actualValue()).isEqualTo("OFF");
        verifyNoInteractions(mqtt);
    }

    @Test void repeatWhileImmediateRunsOnlyWhileActualSourceIsOnAndStaleAlwaysReleases() {
        var rule = automation.saveRule(null, new Save(null, true,
                hold("Обдув при свете", "ON", 20, 50, repeat("immediate", "release"), condition(30))), owner);
        startRules();
        driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(1);
        assertThat(automation.getControl(target.id(), owner).demands()).filteredOn(d -> "rule".equals(d.sourceType())).hasSize(1);

        clock.value = START.plusSeconds(10);
        setFact(source, "OFF");
        startRules();
        driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).noneMatch(d -> !java.util.Set.of("baseline", "emergency").contains(d.sourceType()));

        clock.value = START.plusSeconds(70);
        setFact(source, "ON");
        startRules();
        driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(2);
        clock.value = START.plusSeconds(101);
        startRules();
        driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).noneMatch(d -> !java.util.Set.of("baseline", "emergency").contains(d.sourceType()));
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(2);
        verifyNoInteractions(mqtt);
    }

    @Test void equalPriorityWinnerStaysStableAndDoesNotOscillateOnReconciliation() {
        automation.saveRule(null, new Save(null, true, hold("Первый обдув", "ON", 120, 50, interval(), null)), owner);
        automation.saveRule(null, new Save(null, true, hold("Второй обдув", "OFF", 120, 50, interval(), null)), owner);
        startRules();
        driveControls();
        var selected = automation.getControl(target.id(), owner);
        assertThat(selected.demands()).filteredOn(d -> "rule".equals(d.sourceType())).hasSize(2);
        for (int i = 1; i <= 5; i++) {
            clock.value = START.plusSeconds(i);
            driveControls();
            var repeated = automation.getControl(target.id(), owner);
            assertThat(repeated.sourceId()).isEqualTo(selected.sourceId());
            assertThat(repeated.desiredValue()).isEqualTo(selected.desiredValue());
            assertThat(repeated.expiresAt()).isEqualTo(selected.expiresAt());
        }
        verifyNoInteractions(mqtt);
    }

    @Test void blockedCycleThatNeverStartedIsNotReplayedAfterItsPendingLifetime() {
        setFact(target, "ON");
        automation.saveRule(null, new Save(null, true, hold("Устаревший обдув", "ON", 180, 20, interval(), null)), owner);
        automation.saveRule(null, new Save(null, true, hold("Долгий тихий час", "OFF", 120, 80, interval(), null)), owner);
        startRules();
        driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).filteredOn(d -> "rule".equals(d.sourceType())).hasSize(2);
        clock.value = START.plusSeconds(91);
        driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).filteredOn(d -> "rule".equals(d.sourceType())).singleElement()
                .satisfies(d -> assertThat(d.sourceName()).contains("Долгий тихий час"));
        clock.value = START.plusSeconds(122);
        driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).noneMatch(d -> !java.util.Set.of("baseline", "emergency").contains(d.sourceType()));
        assertThat(current(target)).isEqualTo("OFF");
        verifyNoInteractions(mqtt);
    }

    @Test void afterIntervalWaitsFullOnPeriodAndDoesNotAccumulateMissedCycles() {
        var rule = automation.saveRule(null, new Save(null, true,
                hold("Проветривание", "ON", 20, 50, repeat("after_interval", "release"), condition(180))), owner);
        startRules();
        assertThat(automation.ruleHistory(rule.id(), owner)).isEmpty();
        clock.value = START.plusSeconds(59);
        startRules();
        assertThat(automation.ruleHistory(rule.id(), owner)).isEmpty();
        clock.value = START.plusSeconds(60);
        startRules();
        driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(1);

        clock.value = START.plusSeconds(65);
        setFact(source, "OFF");
        startRules();
        clock.value = START.plusSeconds(70);
        setFact(source, "ON");
        startRules();
        clock.value = START.plusSeconds(129);
        startRules();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(1);
        clock.value = START.plusSeconds(130);
        startRules();
        driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(2);

        clock.value = START.plusSeconds(1000);
        setFact(source, "ON");
        startRules();
        driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSizeLessThanOrEqualTo(3);
        verifyNoInteractions(mqtt);
    }

    @Test void finishKeepsOriginalDeadlineOnOffButMissingTelemetryStillReleasesImmediately() {
        var rule = automation.saveRule(null, new Save(null, true,
                hold("Завершить текущий обдув", "ON", 180, 50, repeat("immediate", "finish"), condition(30))), owner);
        startRules();
        driveControls();
        var deadline = automation.getControl(target.id(), owner).expiresAt();
        clock.value = START.plusSeconds(10);
        setFact(source, "OFF");
        startRules();
        driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).filteredOn(d -> "rule".equals(d.sourceType())).hasSize(1);
        assertThat(automation.getControl(target.id(), owner).expiresAt()).isEqualTo(deadline);
        clock.value = START.plusSeconds(41);
        startRules();
        driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).noneMatch(d -> !java.util.Set.of("baseline", "emergency").contains(d.sourceType()));
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(1);
        verifyNoInteractions(mqtt);
    }

    @Test void oldExclusiveRulesStillConflictAndHoldCannotControlPump() {
        var legacy = new Definition(2, "Прежний свет", "BOX", zone.id(), interval(), null,
                List.of(json.valueToTree(Map.of("type", "set", "resourceId", target.id(), "value", "ON"))), 60);
        var exclusive = automation.saveRule(null, new Save(null, true, legacy), owner);
        var modern = hold("Новый обдув", "ON", 60, 50, interval(), null);
        assertThat(automation.previewRule(null, modern, owner).conflicts()).isNotEmpty();
        assertThatThrownBy(() -> automation.saveRule(null, new Save(null, true, modern), owner))
                .isInstanceOf(DomainException.class);
        automation.toggleRule(exclusive.id(), new Toggle(exclusive.revision(), false), owner);
        var enabled = automation.saveRule(null, new Save(null, true, modern), owner);
        assertThatThrownBy(() -> automation.saveRule(null, new Save(null, true, legacy), owner))
                .isInstanceOf(DomainException.class);

        var pump = zone.slots().stream().filter(s -> "WATER_PUMP".equals(s.role())).findFirst().orElseThrow();
        var forbidden = new Definition(3, "Небезопасный насос", "BOX", zone.id(), interval(), null,
                List.of(json.valueToTree(Map.of("type", "hold", "resourceId", pump.id(), "value", "ON", "durationSeconds", 60, "priority", 50))), 60);
        assertThatThrownBy(() -> automation.saveRule(null, new Save(null, true, forbidden), owner))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> automation.getRule(enabled.id(), new AuthenticatedUser(-99, "admin")))
                .isInstanceOf(DomainException.class);
        verifyNoInteractions(mqtt);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void lightPulseAndHumidityReleaseOnlyTheirOwnDemandsInBothOrders(boolean humidityEndsFirst) {
        humidityClimate(true);
        climateFacts(24d, 75d);
        automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(current(target)).isEqualTo("ON");
        var pulseStart = clock.instant();
        var rule = automation.saveRule(null, new Save(null, true, airflowPulse()), owner);
        startRules(); driveControls();
        var active = automation.getControl(target.id(), owner);
        assertThat(active.sourceId()).isEqualTo(rule.id().toString());
        assertThat(active.expiresAt()).isEqualTo(LocalDateTime.ofInstant(pulseStart.plusSeconds(180), ZoneOffset.UTC));
        assertThat(active.demands()).filteredOn(d -> "ON".equals(d.desiredValue()) && Set.of("rule", "scenario").contains(d.sourceType())).hasSize(2);
        assertThat(active.sources()).anyMatch(d -> d.sourceId().equals(rule.id().toString()));
        int commands = fanCommands.size();
        for (int i = 0; i < 3; i++) { automation.evaluateDemoOwner(owner.id()); startRules(); driveControls(); }
        assertThat(fanCommands).hasSize(commands);
        assertThat(automation.getControl(target.id(), owner).expiresAt()).isEqualTo(active.expiresAt());
        clock.value = START.plusSeconds(humidityEndsFirst ? 60 : 181);
        climateFacts(24d, humidityEndsFirst ? 60d : 76d); recordSwitch(source, "ON"); recordSwitch(target, "ON");
        automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(current(target)).isEqualTo("ON");
        if (humidityEndsFirst) assertThat(automation.getControl(target.id(), owner).demands()).noneMatch(d -> "scenario".equals(d.sourceType()));
        else assertThat(automation.getControl(target.id(), owner).demands()).noneMatch(d -> "rule".equals(d.sourceType()));
        assertThat(fanCommands).hasSize(commands);
        clock.value = START.plusSeconds(200);
        climateFacts(24d, 60d); recordSwitch(source, "ON"); recordSwitch(target, "ON");
        automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(current(target)).isEqualTo("OFF");
        assertThat(automation.getControl(target.id(), owner).sourceType()).isEqualTo("baseline");
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(1);
        startRules(); driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(1);
        assertThat(fanCommands).hasSize(commands + 1);
        verifyNoInteractions(mqtt);
    }

    @Test void humidityRunsOutsidePulseAndWithLightOffAndThresholdIsStrict() {
        humidityClimate(true); clock.value = START.plusSeconds(1); setFact(source, "OFF");
        var rule = automation.saveRule(null, new Save(null, true, airflowPulse()), owner);
        climateFacts(24d, 60d); automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(current(target)).isEqualTo("OFF");
        climateFacts(24d, 60.01d); automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(current(target)).isEqualTo("ON");
        assertThat(automation.ruleHistory(rule.id(), owner)).isEmpty();
        assertThat(automation.getControl(target.id(), owner).sources()).anyMatch(src -> src.sourceId().equals(rule.id().toString()));
        climateFacts(24d, 59.9d); automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(current(target)).isEqualTo("OFF");
        assertThat(automation.getControl(target.id(), owner).sourceType()).isEqualTo("baseline");
        verifyNoInteractions(mqtt);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void combinedClimateReturnsDemoFanToBaselineAfterBothReleaseOrders(boolean temperatureEndsFirst) {
        exhaustClimate("temperature_and_humidity", true);
        assertThat(automation.getControl(target.id(), owner).policy().baseline()).isEqualTo("OFF");
        climateFacts(31d, 75d);
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        var both = automation.getControl(target.id(), owner);
        assertThat(both.reason()).isEqualTo("Температура и влажность требуют обдува");
        assertThat(both.actualValue()).isEqualTo("ON");
        assertThat(both.actualConfirmed()).isTrue();
        int startedCommands = fanCommands.size();

        climateFacts(temperatureEndsFirst ? 24d : 27.5d, temperatureEndsFirst ? 75d : 60d);
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        var remaining = automation.getControl(target.id(), owner);
        assertThat(remaining.reason()).startsWith(temperatureEndsFirst ? "Влажность воздуха" : "Температура");
        assertThat(remaining.actualValue()).isEqualTo("ON");
        assertThat(remaining.actualConfirmed()).isTrue();
        assertThat(fanCommands).hasSize(startedCommands);

        climateFacts(24d, 60d);
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        var baseline = automation.getControl(target.id(), owner);
        assertThat(baseline.sourceType()).isEqualTo("baseline");
        assertThat(baseline.actualValue()).isEqualTo("OFF");
        assertThat(baseline.actualConfirmed()).isTrue();
        assertThat(fanCommands).hasSize(startedCommands + 1).last().isEqualTo("OFF");
        verifyNoInteractions(mqtt);
    }

    @Test void humidityOnDoesNotSetTemperatureHysteresisInCombinedClimate() {
        exhaustClimate("temperature_and_humidity", true);
        climateFacts(24d, 75d);
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        assertThat(current(target)).isEqualTo("ON");

        climateFacts(27.5d, 60d);
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        var baseline = automation.getControl(target.id(), owner);
        assertThat(baseline.sourceType()).isEqualTo("baseline");
        assertThat(baseline.actualValue()).isEqualTo("OFF");
        assertThat(baseline.actualConfirmed()).isTrue();
        verifyNoInteractions(mqtt);
    }

    @Test void combinedClimateReleasesToConfiguredOnBaseline() {
        var policy = automation.getControl(target.id(), owner).policy();
        automation.setControlPolicy(target.id(),
                new ru.growerhub.backend.automation.contract.ControlData.Policy(policy.revision(), policy.bindingToken(), "ON", "OFF"), owner);
        exhaustClimate("temperature_and_humidity", true);
        climateFacts(31d, 75d);
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        int startedCommands = fanCommands.size();

        climateFacts(24d, 60d);
        automation.evaluateDemoOwner(owner.id());
        driveControls();
        var baseline = automation.getControl(target.id(), owner);
        assertThat(baseline.sourceType()).isEqualTo("baseline");
        assertThat(baseline.actualValue()).isEqualTo("ON");
        assertThat(baseline.actualConfirmed()).isTrue();
        assertThat(fanCommands).hasSize(startedCommands);
        verifyNoInteractions(mqtt);
    }

    @Test void exactThirtyMinutePeriodDoesNotRestartWhenHumidityReleasesAfterPulse() {
        humidityClimate(true); climateFacts(24d, 75d); automation.evaluateDemoOwner(owner.id()); driveControls();
        var anchor = clock.instant();
        var rule = automation.saveRule(null, new Save(null, true, airflowPulse()), owner);
        startRules(); driveControls();
        clock.value = anchor.plusSeconds(181); recordSwitch(source, "ON"); recordSwitch(target, "ON");
        climateFacts(24d, 75d); automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(1);
        clock.value = anchor.plusSeconds(400); recordSwitch(source, "ON"); recordSwitch(target, "ON");
        climateFacts(24d, 55d); automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(current(target)).isEqualTo("OFF");
        clock.value = anchor.plusSeconds(1799); recordSwitch(source, "ON"); recordSwitch(target, "OFF");
        climateFacts(24d, 55d); automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(1);
        clock.value = anchor.plusSeconds(1800); recordSwitch(source, "ON"); recordSwitch(target, "OFF");
        climateFacts(24d, 55d); automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(automation.ruleHistory(rule.id(), owner)).hasSize(2);
        assertThat(current(target)).isEqualTo("ON");
        assertThat(automation.getControl(target.id(), owner).expiresAt()).isEqualTo(LocalDateTime.ofInstant(anchor.plusSeconds(1980), ZoneOffset.UTC));
        verifyNoInteractions(mqtt);
    }

    @Test void humidityFanDoesNotNeedTemperatureAndMissingTemperatureCannotOverrideIt() {
        humidityClimate(true);
        var current = currentZone();
        automation.replaceGreenhouseSlots(owner, zone.id(), new SaveZoneSlotsRequest(current.slots().stream()
                .filter(r -> !"AIR_TEMPERATURE_SENSOR".equals(r.role())).map(this::requestFor).toList(), false));
        climateFacts(null, 75d); automation.evaluateDemoOwner(owner.id()); driveControls();
        var state = automation.getControl(target.id(), owner);
        assertThat(state.desiredValue()).isEqualTo("ON"); assertThat(state.actualConfirmed()).isTrue();
        assertThat(state.warning()).isNull();
        var readiness = currentZone().readiness().get("BOX_CLIMATE");
        assertThat(readiness.outputs().get("EXHAUST_SWITCH").ready()).isTrue();
        assertThat(readiness.outputs().get("COOLING_REQUEST").ready()).isFalse();
        verifyNoInteractions(mqtt);
    }

    @Test void highTemperatureStillRequestsParentCoolingWhenHumidityDoesNotRequestFan() {
        humidityClimate(true); climateFacts(35d, 55d);
        var farm = automation.getFarmsOverview(owner).farms().getFirst();
        automation.replaceUserFarmScenarios(owner, farm.id(), new SaveScenariosRequest(farm.scenarios().stream()
                .map(c -> new ScenarioConfigRequest(c.scenarioType(), true, c.config())).toList()));
        automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(currentZone().states().stream().filter(v -> "BOX_CLIMATE".equals(v.scenarioType())).findFirst().orElseThrow().acRequestActive()).isTrue();
        assertThat(automation.getControl(target.id(), owner).demands()).noneMatch(d -> "scenario".equals(d.sourceType()));
        var ac = farm.slots().stream().filter(r -> "AC_SWITCH".equals(r.role())).findFirst().orElseThrow();
        assertThat(automation.getControl(ac.id(), owner).desiredValue()).isEqualTo("ON");
        assertThat(automation.getControl(ac.id(), owner).actualConfirmed()).isTrue();
        climateFacts(28d, 55d); automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(currentZone().states().stream().filter(v -> "BOX_CLIMATE".equals(v.scenarioType())).findFirst().orElseThrow().acRequestActive()).isTrue();
        climateFacts(27d, 55d); automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(currentZone().states().stream().filter(v -> "BOX_CLIMATE".equals(v.scenarioType())).findFirst().orElseThrow().acRequestActive()).isFalse();
        assertThat(automation.getControl(ac.id(), owner).desiredValue()).isEqualTo("OFF");
        verifyNoInteractions(mqtt);
    }

    @Test void assignmentUsesCanonicalCandidatesAndPreservesOtherBindingsAndPolicies() {
        var before = currentZone();
        var policy = automation.getControl(source.id(), owner).policy();
        automation.setControlPolicy(source.id(), new ControlData.Policy(policy.revision(), policy.bindingToken(), "ON", "OFF"), owner);
        var savedPolicy = automation.getControl(source.id(), owner).policy();
        demo.addDevice(owner, new ru.growerhub.backend.demo.contract.DemoData.AddDevice("fan", "Новый обдув"));
        var options = assistant.read("gh_farm_report", json.valueToTree(Map.of("scopeType", "BOX", "scopeId", zone.id(), "role", "EXHAUST_SWITCH")), owner);
        var selected = java.util.stream.StreamSupport.stream(options.path("candidates").spliterator(), false)
                .filter(c -> c.path("label").asText().contains("Новый обдув")).findFirst().orElseThrow().path("slot");
        var payload = json.valueToTree(Map.of("scopeType", "BOX", "scopeId", zone.id(), "slot", selected));
        var prepared = assistant.prepare("slot", payload, owner);
        assertThat(currentZone().slots()).extracting(ResourceBinding::id).containsExactlyElementsOf(before.slots().stream().map(ResourceBinding::id).toList());
        var otherZone = automation.getFarmsOverview(owner).farms().getFirst().greenhouses().get(1);
        automation.updateGreenhouse(owner, otherZone.id(), new SaveGreenhouseRequest(null, "Изменено в другой теплице", null));
        assistant.apply("slot", prepared.payload(), prepared.fingerprint(), UUID.randomUUID(), owner);
        var after = currentZone();
        for (var binding : before.slots()) if (!"EXHAUST_SWITCH".equals(binding.role()))
            assertThat(after.slots().stream().filter(r -> r.role().equals(binding.role())).findFirst().orElseThrow().id()).isEqualTo(binding.id());
        assertThat(automation.getControl(source.id(), owner).policy()).isEqualTo(savedPolicy);
        assertThat(after.slots().stream().filter(r -> "EXHAUST_SWITCH".equals(r.role())).findFirst().orElseThrow().zigbeeIeeeAddress()).isEqualTo(selected.path("zigbee_ieee_address").asText());
        var altered = payload.deepCopy(); ((com.fasterxml.jackson.databind.node.ObjectNode) altered.path("slot")).put("on_value", "OFF");
        assertThatThrownBy(() -> assistant.prepare("slot", altered, owner)).isInstanceOf(DomainException.class);
        demo.addDevice(owner, new ru.growerhub.backend.demo.contract.DemoData.AddDevice("air", "Свободный датчик"));
        var sensors = assistant.read("gh_farm_report", json.valueToTree(Map.of("scopeType", "BOX", "scopeId", zone.id(), "role", "AIR_HUMIDITY_SENSOR")), owner);
        var sensor = java.util.stream.StreamSupport.stream(sensors.path("candidates").spliterator(), false)
                .filter(c -> "ZIGBEE_DEVICE".equals(c.path("slot").path("source_type").asText())).findFirst().orElseThrow().path("slot").deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) sensor).put("zigbee_property", "temperature");
        assertThatThrownBy(() -> assistant.prepare("slot", json.valueToTree(Map.of("scopeType", "BOX", "scopeId", zone.id(), "slot", sensor)), owner)).isInstanceOf(DomainException.class);
        verifyNoInteractions(mqtt);
    }

    @Test void climateWarningsApplyOnlyToTheOutputWhoseInputIsMissing() {
        var off = automation.getControl(target.id(), owner).policy();
        automation.setControlPolicy(target.id(), new ControlData.Policy(off.revision(), off.bindingToken(), "OFF", "OFF"), owner);
        humidityClimate(true); climateFacts(35d, 75d); automation.evaluateDemoOwner(owner.id()); driveControls();
        clock.value = START.plusSeconds(1200);
        recordSwitch(source, "ON"); recordSwitch(target, "ON"); climateFacts(null, 76d);
        automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(automation.getControl(target.id(), owner).desiredValue()).isEqualTo("ON");
        assertThat(automation.getControl(target.id(), owner).warning()).isNull();
        assertThat(currentZone().states().stream().filter(v -> "BOX_CLIMATE".equals(v.scenarioType())).findFirst().orElseThrow().acRequestActive()).isTrue();
        clock.value = START.plusSeconds(2400);
        recordSwitch(source, "ON"); recordSwitch(target, "ON"); climateFacts(35d, null);
        automation.evaluateDemoOwner(owner.id()); driveControls();
        var control = automation.getControl(target.id(), owner);
        assertThat(control.sourceType()).isEqualTo("emergency");
        assertThat(control.warning()).contains("влажности");
        assertThat(control.desiredValue()).isEqualTo("OFF");
        verifyNoInteractions(mqtt);
    }

    @Test void missedLightReportDoesNotInterruptHumidityOrIssueAStop() {
        exhaustClimate("temperature_and_humidity", true);
        climateFacts(20d, 65d); automation.evaluateDemoOwner(owner.id()); driveControls();
        automation.saveRule(null, new Save(null, true, airflowPulse()), owner);
        startRules(); driveControls();
        fanCommands.clear();
        clock.value = START.plusSeconds(125);
        recordSwitch(target, "ON"); climateFacts(20d, 65d);
        automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        var control = automation.getControl(target.id(), owner);
        assertThat(control.sourceType()).isEqualTo("scenario");
        assertThat(control.warning()).contains("свежих");
        assertThat(control.desiredValue()).isEqualTo("ON");
        assertThat(control.actualConfirmed()).isTrue();
        assertThat(fanCommands).isEmpty();
        climateFacts(20d, 50d); automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(current(target)).isEqualTo("OFF");
        verifyNoInteractions(mqtt);
    }

    @Test void climateFanKeepsConfirmedOnThroughDayLongGapThenReleasesAfterRecovery() {
        exhaustClimate("temperature_and_humidity", true);
        climateFacts(20d, 65d); automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(current(target)).isEqualTo("ON");
        fanCommands.clear();
        clock.value = START.plusSeconds(910);
        automation.evaluateDemoOwner(owner.id()); driveControls();
        var status = automation.getControl(target.id(), owner);
        assertThat(status.sourceType()).isEqualTo("emergency");
        assertThat(status.desiredValue()).isEqualTo("ON");
        assertThat(status.warning()).contains("влажности");
        assertThat(status.actualConfirmed()).isFalse();
        clock.value = START.plusSeconds(90000);
        recordSwitch(target, "ON"); automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(automation.getControl(target.id(), owner).actualConfirmed()).isTrue();
        assertThat(fanCommands).isEmpty();
        climateFacts(20d, 55d); automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(automation.getControl(target.id(), owner).warning()).isNull();
        assertThat(current(target)).isEqualTo("OFF");
        assertThat(fanCommands).containsExactly("OFF");
        verifyNoInteractions(mqtt);
    }

    @Test void missingClimateDoesNotStartStoppedFanAndValidHoldStillWorks() {
        humidityClimate(true); climateFacts(23d, 55d); automation.evaluateDemoOwner(owner.id()); driveControls();
        clock.value = START.plusSeconds(1000);
        recordSwitch(source, "ON"); recordSwitch(target, "OFF"); automation.evaluateDemoOwner(owner.id()); driveControls();
        assertThat(automation.getControl(target.id(), owner).desiredValue()).isEqualTo("OFF");
        automation.saveRule(null, new Save(null, true, airflowPulse()), owner);
        startRules(); driveControls();
        assertThat(automation.getControl(target.id(), owner).sourceType()).isEqualTo("rule");
        assertThat(current(target)).isEqualTo("ON");
        clock.value = START.plusSeconds(1182);
        recordSwitch(source, "ON"); recordSwitch(target, "ON"); startRules(); driveControls();
        assertThat(current(target)).isEqualTo("OFF");
        verifyNoInteractions(mqtt);
    }

    @Test void everySupportedRoleUsesItsCanonicalCandidateAndUnrelatedSlotsKeepTheirIds() {
        demo.addDevice(owner, new ru.growerhub.backend.demo.contract.DemoData.AddDevice("ac", "Запасное устройство"));
        for (String role : List.of("AC_SWITCH", "AIR_TEMPERATURE_SENSOR", "AIR_HUMIDITY_SENSOR", "SOIL_MOISTURE_SENSOR", "LEAK_SENSOR", "EXHAUST_SWITCH", "LIGHT_SWITCH", "WATER_PUMP")) {
            var before = currentZone(); var current = before.slots().stream().filter(r -> role.equals(r.role())).findFirst().orElse(null);
            var options = automation.slotOptions(owner, "BOX", zone.id(), role); assertThat(options.candidates()).isNotEmpty();
            var chosen = options.candidates().stream().filter(c -> current != null && samePhysical(c.slot(), current)).findFirst()
                    .orElseGet(() -> options.candidates().stream().filter(c -> c.placements().isEmpty()).findFirst().orElseThrow());
            var change = new SlotChange("BOX", zone.id(), chosen.slot(), false);
            var preview = automation.previewSlotChange(owner, change);
            automation.applySlotChange(owner, change, preview.fingerprint());
            var after = currentZone();
            assertThat(after.slots()).anyMatch(r -> role.equals(r.role()));
            for (var old : before.slots()) if (!role.equals(old.role()))
                assertThat(after.slots().stream().filter(r -> r.role().equals(old.role())).findFirst().orElseThrow().id()).isEqualTo(old.id());
        }
        var foreign = demo.createGuest("ru", "Europe/Moscow", "slot-isolation-" + UUID.randomUUID());
        var stranger = new AuthenticatedUser(foreign.dataUserId(), "demo");
        var foreignZone = automation.getFarmsOverview(stranger).farms().getFirst().greenhouses().getFirst();
        assertThatThrownBy(() -> automation.slotOptions(owner, "BOX", foreignZone.id(), "EXHAUST_SWITCH")).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> automation.slotOptions(new AuthenticatedUser(-99, "admin"), "BOX", zone.id(), "EXHAUST_SWITCH")).isInstanceOf(DomainException.class);
        verifyNoInteractions(mqtt);
    }

    @Test void staleRoleProposalIsRejectedAndExplicitMoveKeepsOtherAssignments() {
        demo.addDevice(owner, new ru.growerhub.backend.demo.contract.DemoData.AddDevice("fan", "Вариант А"));
        demo.addDevice(owner, new ru.growerhub.backend.demo.contract.DemoData.AddDevice("fan", "Вариант Б"));
        var options = automation.slotOptions(owner, "BOX", zone.id(), "EXHAUST_SWITCH");
        var first = options.candidates().stream().filter(c -> c.label().contains("Вариант А")).findFirst().orElseThrow();
        var second = options.candidates().stream().filter(c -> c.label().contains("Вариант Б")).findFirst().orElseThrow();
        var stale = new SlotChange("BOX", zone.id(), first.slot(), false); var oldPreview = automation.previewSlotChange(owner, stale);
        var newer = new SlotChange("BOX", zone.id(), second.slot(), false); var fresh = automation.previewSlotChange(owner, newer);
        automation.applySlotChange(owner, newer, fresh.fingerprint());
        assertThatThrownBy(() -> automation.applySlotChange(owner, stale, oldPreview.fingerprint())).isInstanceOf(DomainException.class).hasMessageContaining("изменились");
        var from = automation.getFarmsOverview(owner).farms().getFirst().greenhouses().stream().filter(g -> !g.id().equals(zone.id())).findFirst().orElseThrow();
        var fromFan = from.slots().stream().filter(r -> "EXHAUST_SWITCH".equals(r.role())).findFirst().orElseThrow();
        var moving = automation.slotOptions(owner, "BOX", zone.id(), "EXHAUST_SWITCH").candidates().stream().filter(c -> samePhysical(c.slot(), fromFan)).findFirst().orElseThrow();
        assertThatThrownBy(() -> automation.previewSlotChange(owner, new SlotChange("BOX", zone.id(), moving.slot(), false))).isInstanceOf(DomainException.class);
        var move = new SlotChange("BOX", zone.id(), moving.slot(), true); var review = automation.previewSlotChange(owner, move);
        assertThat(review.movedFrom()).singleElement().satisfies(place -> assertThat(place.scopeId()).isEqualTo(from.id()));
        automation.applySlotChange(owner, move, review.fingerprint());
        var fromAfter = automation.getFarmsOverview(owner).farms().getFirst().greenhouses().stream().filter(g -> g.id().equals(from.id())).findFirst().orElseThrow();
        assertThat(fromAfter.slots()).noneMatch(r -> "EXHAUST_SWITCH".equals(r.role()));
        for (var old : from.slots()) if (!"EXHAUST_SWITCH".equals(old.role()))
            assertThat(fromAfter.slots().stream().filter(r -> old.role().equals(r.role())).findFirst().orElseThrow().id()).isEqualTo(old.id());
        verifyNoInteractions(mqtt);
    }

    @Test void configuredSourcesRemainVisibleWhenDisabledOrBetweenRunsAndNamesMustBeUnambiguous() {
        var inactive = automation.saveRule(null, new Save(null, false, airflowPulse()), owner);
        clock.value = START.plusSeconds(1); setFact(source, "OFF");
        var idle = automation.saveRule(null, new Save(null, true, airflowPulse()), owner);
        startRules(); driveControls();
        var control = automation.getControl(target.id(), owner);
        assertThat(control.sources()).filteredOn(src -> "rule".equals(src.sourceType())).hasSize(2);
        assertThat(control.sources()).filteredOn(src -> src.sourceId().equals(inactive.id().toString())).singleElement().satisfies(src -> assertThat(src.enabled()).isFalse());
        assertThat(control.sources()).anyMatch(src -> src.sourceId().equals(idle.id().toString()));
        assertThat(control.demands()).noneMatch(d -> "rule".equals(d.sourceType()));
        var anotherFarm = automation.createUserFarm(owner, new SaveRoomRequest("Вторая ферма", true)).farms().stream()
                .filter(f -> f.name().equals("Вторая ферма")).findFirst().orElseThrow();
        automation.createGreenhouse(owner, anotherFarm.id(), new SaveBoxRequest(zone.name(), true));
        assertThatThrownBy(() -> assistant.read("gh_farm_report", json.valueToTree(Map.of("zoneName", zone.name())), owner)).isInstanceOf(DomainException.class).hasMessageContaining("Уточните");
        verifyNoInteractions(mqtt);
    }

    private boolean samePhysical(ResourceBindingRequest candidate, ResourceBinding current) {
        if (!java.util.Objects.equals(candidate.sourceType(), current.sourceType())) return false;
        if ("NATIVE_SENSOR".equals(candidate.sourceType())) return java.util.Objects.equals(candidate.nativeSensorId(), current.nativeSensorId());
        if ("NATIVE_PUMP".equals(candidate.sourceType())) return java.util.Objects.equals(candidate.nativePumpId(), current.nativePumpId());
        return java.util.Objects.equals(candidate.zigbeeCoordinatorId(), current.zigbeeCoordinatorId())
                && java.util.Objects.equals(candidate.zigbeeIeeeAddress(), current.zigbeeIeeeAddress())
                && java.util.Objects.equals(candidate.zigbeeProperty(), current.zigbeeProperty());
    }

    @Test void assistantCanPrepareBothOwnerExamplesUsingTheExistingToolsAndSharedFacade() {
        climateFacts(24d, 75d);
        var before = currentZone().scenarios().stream().filter(c -> "BOX_CLIMATE".equals(c.scenarioType())).findFirst().orElseThrow();
        var proposedClimate = assistant.prepare("scenario", json.valueToTree(Map.of("scopeType", "BOX", "scopeId", zone.id(), "scenarioType", "BOX_CLIMATE", "enabled", true,
                "config", Map.of("exhaust_mode", "humidity", "exhaust_humidity_above_percent", 60))), owner);
        assertThat(currentZone().scenarios().stream().filter(c -> "BOX_CLIMATE".equals(c.scenarioType())).findFirst().orElseThrow().enabled()).isFalse();
        assertThat(proposedClimate.payload().path("config").path("ac_request_above_c").asDouble()).isEqualTo(((Number) before.config().get("ac_request_above_c")).doubleValue());
        assistant.apply("scenario", proposedClimate.payload(), proposedClimate.fingerprint(), UUID.randomUUID(), owner);
        var ruleSchema = assistant.read("gh_rule_details", json.valueToTree(Map.of("zoneName", zone.name())), owner);
        assertThat(ruleSchema.has("schema")).isTrue(); assertThat(ruleSchema.has("farm")).isTrue();
        var proposedPulse = assistant.prepare("rule", json.valueToTree(Map.of("enabled", true, "definition", airflowPulse())), owner);
        assertThat(automation.listRules(owner)).isEmpty();
        assertThat(proposedPulse.payload().path("definition").path("trigger").path("seconds").asInt()).isEqualTo(1800);
        assertThat(proposedPulse.payload().path("definition").path("actions").get(0).path("durationSeconds").asInt()).isEqualTo(180);
        assistant.apply("rule", proposedPulse.payload(), proposedPulse.fingerprint(), UUID.randomUUID(), owner);
        automation.evaluateDemoOwner(owner.id()); startRules(); driveControls();
        assertThat(automation.getControl(target.id(), owner).demands()).filteredOn(d -> Set.of("rule", "scenario").contains(d.sourceType())).hasSize(2);
        assertThat(current(target)).isEqualTo("ON"); verifyNoInteractions(mqtt);
    }

    private Greenhouse currentZone() {
        return automation.getFarmsOverview(owner).farms().getFirst().greenhouses().stream().filter(g -> g.id().equals(zone.id())).findFirst().orElseThrow();
    }
    private ResourceBindingRequest requestFor(ResourceBinding r) {
        return new ResourceBindingRequest(r.role(), r.sourceType(), r.nativeSensorId(), r.nativePumpId(), r.zigbeeCoordinatorId(), r.zigbeeIeeeAddress(), r.zigbeeProperty(), r.commandProperty(), r.onValue(), r.offValue());
    }
    private void humidityClimate(boolean enabled) {
        exhaustClimate("humidity", enabled);
    }
    private void exhaustClimate(String mode, boolean enabled) {
        var configs = currentZone().scenarios();
        automation.replaceGreenhouseScenarios(owner, zone.id(), new SaveScenariosRequest(configs.stream().map(c -> {
            var config = new java.util.LinkedHashMap<>(c.config());
            if ("BOX_CLIMATE".equals(c.scenarioType())) { config.put("exhaust_mode", mode); config.put("exhaust_humidity_above_percent", 60d); }
            return new ScenarioConfigRequest(c.scenarioType(), "BOX_CLIMATE".equals(c.scenarioType()) && enabled, config);
        }).toList()));
    }
    private Definition airflowPulse() {
        return hold("Обдув3мин/30мин при свете", "ON", 180, 50,
                json.valueToTree(Map.of("type", "repeat_while", "seconds", 1800, "first", "immediate", "onConditionLoss", "release")), condition(120));
    }
    private void climateFacts(Double temperature, Double humidity) {
        if (!clock.instant().isAfter(lastClimateFact)) clock.value = lastClimateFact.plusMillis(1);
        lastClimateFact = clock.instant();
        var air = currentZone().slots().stream().filter(r -> "AIR_HUMIDITY_SENSOR".equals(r.role())).findFirst().orElseThrow();
        var controller = automation.getFarmsOverview(owner).resourceCatalog().nativeDevices().stream()
                .filter(d -> d.sensors().stream().anyMatch(sensor -> sensor.id().equals(air.nativeSensorId()))).findFirst().orElseThrow();
        var state = json.createObjectNode(); var values = state.putObject("air"); values.put("available", true); values.put("status", "OK");
        if (temperature != null) values.put("temperature", temperature); if (humidity != null) values.put("humidity", humidity);
        nativeDevices.handleSimulatedState(controller.deviceId(), json.convertValue(state, ru.growerhub.backend.device.contract.DeviceShadowState.class), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }
    private void recordSwitch(ResourceBinding resource, String value) {
        var device = automation.getFarmsOverview(owner).resourceCatalog().zigbeeDevices().stream()
                .filter(d -> d.coordinatorId().equals(resource.zigbeeCoordinatorId()) && d.ieeeAddress().equals(resource.zigbeeIeeeAddress())).findFirst().orElseThrow();
        zigbee.recordSimulatedSnapshot(zigbee.getSimulationCoordinator(owner.id()).id(), ru.growerhub.backend.zigbee.contract.ZigbeeMqttMessageType.DEVICE_STATE,
                device.friendlyName(), Map.of(resource.commandProperty(), value), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
    }

    private Definition hold(String name, String value, int seconds, int priority, JsonNode trigger, JsonNode condition) {
        return new Definition(3, name, "BOX", zone.id(), trigger, condition,
                List.of(json.valueToTree(Map.of("type", "hold", "resourceId", target.id(), "value", value,
                        "durationSeconds", seconds, "priority", priority))), 60);
    }

    private JsonNode interval() {
        return json.valueToTree(Map.of("type", "interval", "seconds", 3600, "anchor", START.toString()));
    }

    private JsonNode repeat(String first, String loss) {
        return json.valueToTree(Map.of("type", "repeat_while", "seconds", 60, "first", first, "onConditionLoss", loss));
    }

    private JsonNode condition(int maxAge) {
        return json.valueToTree(Map.of("type", "sensor", "resourceId", source.id(), "op", "eq", "value", "ON", "maxAgeSeconds", maxAge));
    }

    private void startRules() {
        automation.evaluateRules(owner.id());
        for (int i = 0; i < 8; i++) {
            var step = automation.claimRuleStep(owner.id());
            if (step == null) break;
            automation.finishRuleStep(step, automation.executeRuleStep(step), true);
        }
    }

    private void driveControls() {
        for (int pass = 0; pass < 3; pass++) {
            automation.reconcileControls(owner.id());
            for (int i = 0; i < 8; i++) {
                var step = automation.claimControlCommand(owner.id());
                if (step == null) break;
                if (step.coordinatorId().equals(target.zigbeeCoordinatorId()) && step.ieeeAddress().equals(target.zigbeeIeeeAddress())) fanCommands.add(step.value());
                automation.executeControlCommand(step);
                automation.finishControlCommand(step, true);
            }
        }
    }

    private void setFact(ResourceBinding binding, String value) {
        if (source != null && binding.id().equals(source.id())) {
            var policy = automation.getControl(binding.id(), owner).policy();
            automation.setControlPolicy(binding.id(), new ru.growerhub.backend.automation.contract.ControlData.Policy(policy.revision(), policy.bindingToken(), value, "OFF"), owner);
        }
        zigbee.setDeviceProperty(owner, binding.zigbeeCoordinatorId(), binding.zigbeeIeeeAddress(), binding.commandProperty(), value);
    }

    private Object current(ResourceBinding binding) {
        return automation.getFarmsOverview(owner).farms().getFirst().greenhouses().stream()
                .flatMap(g -> g.slots().stream()).filter(s -> s.id().equals(binding.id())).findFirst().orElseThrow().currentValue();
    }
}
