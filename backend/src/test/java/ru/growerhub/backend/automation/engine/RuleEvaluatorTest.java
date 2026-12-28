package ru.growerhub.backend.automation.engine;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import ru.growerhub.backend.automation.contract.AutomationData.ResourceBinding;
import ru.growerhub.backend.automation.contract.RuleData.Definition;
import ru.growerhub.backend.common.config.automation.RuleSettings;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.plant.contract.PlantInfo;
class RuleEvaluatorTest {
    final ObjectMapper json = new ObjectMapper();
    final RuleEvaluator engine = new RuleEvaluator(new RuleSettings(50, 16, 5, 64, 60, 86400, 300, 1800, 900, 60, 5000, 60, 50, 31536000, 1800, 90, 3, 64),
            new ru.growerhub.backend.common.config.automation.ControlSettings(1000, 30, 120, 120, 10, 20, 200, 1, 100, 1, 86400, 900, 16, 90, 90, 200, 3600000, 10));
    final Instant at = Instant.parse("2026-10-18T09:00:00Z");
    JsonNode node(String text) throws Exception { return json.readTree(text); }
    Definition rule(JsonNode condition) throws Exception {
        return new Definition(1, "Рассада", "ROOM", 1, node("{\"type\":\"interval\",\"seconds\":60,\"anchor\":\"2026-10-18T09:00:00Z\"}"), condition,
            List.of(node("{\"type\":\"notify\",\"text\":\"Проверьте растения\"}")), 60);
    }
    RuleEvaluator.Context context(Instant now, Object value, Instant seen) {
        var sensor = new ResourceBinding(1, "ROOM", 1, "AIR_TEMPERATURE", "ZIGBEE", null, null, UUID.randomUUID(), "0x1", "temperature", null, null, null,
            value, LocalDateTime.ofInstant(seen, ZoneOffset.UTC), "ONLINE", null, "Температура", true, null);
        return new RuleEvaluator.Context(Map.of(1, sensor), Map.of(8, new PlantInfo(8, "Роза", null, null, "flower", "rose", "flowering", 1)), ZoneOffset.UTC, now);
    }
    Definition connectionLossRule() throws Exception {
        return new Definition(2, "Связь со светом", "BOX", 1,
                node("{\"type\":\"connection_lost\",\"resourceId\":1,\"seconds\":10800}"), null,
                List.of(node("{\"type\":\"notify\",\"text\":\"Проверьте розетку света\"}")), 60);
    }
    RuleEvaluator.Context lightContext(Instant now, Instant liveAt, Instant propertyAt) {
        var coordinator = UUID.fromString("00000000-0000-0000-0000-000000000001");
        var connection = new ResourceBinding(1, "BOX", 1, "LIGHT_SWITCH", "ZIGBEE_DEVICE", null, null, coordinator,
                "0x1", "state", "state", "ON", "OFF", "OFF", liveAt == null ? null : LocalDateTime.ofInstant(liveAt, ZoneOffset.UTC),
                "warning", "нет связи", "Свет", true, null);
        var property = new ResourceBinding(1, "BOX", 1, "LIGHT_SWITCH", "ZIGBEE_DEVICE", null, null, coordinator,
                "0x1", "state", "state", "ON", "OFF", "OFF", LocalDateTime.ofInstant(propertyAt, ZoneOffset.UTC),
                "warning", "нет связи", "Свет", false, "нет связи");
        return new RuleEvaluator.Context(Map.of(1, property), Map.of(), ZoneOffset.UTC, now, Map.of(1, connection));
    }
    @Test void connectionLossUsesLiveDeviceMessagesAndSurvivesSerializedRuntime() throws Exception {
        var definition = connectionLossRule(); var runtime = json.createObjectNode();
        engine.validate(definition, lightContext(at, at, at));
        assertThat(engine.evaluate(definition, lightContext(at.plusSeconds(10799), at, at), runtime).ready()).isFalse();
        var due = engine.evaluate(definition, lightContext(at.plusSeconds(10800), at, at), runtime);
        assertThat(due.ready()).isTrue();
        runtime.put("notifiedConnection", due.key());
        runtime = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(runtime.toString());
        assertThat(engine.evaluate(definition, lightContext(at.plusSeconds(86400), at, at), runtime).ready()).isFalse();
        assertThat(engine.evaluate(definition, lightContext(at.plusSeconds(10800), at.plusSeconds(10800), at), runtime).ready()).isFalse();
        assertThat(engine.evaluate(definition, lightContext(at.plusSeconds(21600), at.plusSeconds(10800), at), runtime).ready()).isTrue();
    }
    @Test void connectionLossDoesNotInventLastContactOrUseAnOldSwitchProperty() throws Exception {
        var definition = connectionLossRule(); var runtime = json.createObjectNode();
        assertThat(engine.evaluate(definition, lightContext(at, null, at), runtime).ready()).isFalse();
        assertThat(engine.evaluate(definition, lightContext(at, at.plusSeconds(1), at), runtime).ready()).isFalse();
        assertThat(engine.evaluate(definition, lightContext(at.plusSeconds(20000), at.plusSeconds(20000), at), runtime).ready()).isFalse();
        var timing = engine.timing(definition, lightContext(at, at, at));
        assertThat(timing.nextRuns()).isEmpty();
        assertThat(timing.notes()).containsExactly("connection_loss_once");
    }
    @Test void connectionLossCannotControlEquipmentOrWatchAnotherResourceType() throws Exception {
        var definition = connectionLossRule();
        var command = new Definition(2, definition.name(), "BOX", 1, definition.trigger(), null,
                List.of(node("{\"type\":\"set\",\"resourceId\":1,\"value\":\"OFF\"}")), 60);
        assertThatThrownBy(() -> engine.validate(command, lightContext(at, at, at))).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> engine.validate(definition, context(at, 25, at))).isInstanceOf(DomainException.class);
    }
    @Test void staleOrMissingDataNeverBecomesTrueThroughNegation() throws Exception {
        var d = rule(node("{\"type\":\"not\",\"condition\":{\"type\":\"sensor\",\"resourceId\":1,\"op\":\"gt\",\"value\":25,\"maxAgeSeconds\":60}}"));
        engine.validate(d, context(at, 28, at));
        assertThat(engine.evaluate(d, context(at, 20, at.minusSeconds(61)), json.createObjectNode()).ready()).isFalse();
        assertThat(engine.evaluate(d, context(at, "NaN", at), json.createObjectNode()).ready()).isFalse();
        assertThat(engine.evaluate(d, context(at, 20, at), json.createObjectNode()).ready()).isTrue();
    }
    @Test void holdAndHysteresisSurviveSerializationAndResetOnMissingData() throws Exception {
        var d = rule(node("{\"type\":\"sensor\",\"resourceId\":1,\"op\":\"gt\",\"value\":25,\"hysteresis\":2,\"holdSeconds\":60,\"maxAgeSeconds\":90}"));
        var state = json.createObjectNode();
        assertThat(engine.evaluate(d, context(at, 26, at), state).ready()).isFalse();
        state = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(state.toString());
        assertThat(engine.evaluate(d, context(at.plusSeconds(60), 24, at.plusSeconds(60)), state).ready()).isTrue();
        assertThat(engine.evaluate(d, context(at.plusSeconds(61), 24, at.minusSeconds(91)), state).ready()).isFalse();
        assertThat(engine.evaluate(d, context(at.plusSeconds(62), 26, at.plusSeconds(62)), state).ready()).isFalse();
        assertThat(engine.evaluate(d, context(at.plusSeconds(122), 26, at.plusSeconds(122)), state).ready()).isTrue();
    }
    @Test void plantStageAndOvernightWindowUseAccountTimezone() throws Exception {
        var d = rule(node("{\"type\":\"all\",\"conditions\":[{\"type\":\"stage\",\"plantId\":8,\"stage\":\"flowering\"},{\"type\":\"time\",\"from\":\"22:00\",\"until\":\"03:00\",\"days\":[7]}]}"));
        var c = context(at, 25, at);
        assertThat(engine.evaluate(d, new RuleEvaluator.Context(c.resources(), c.plants(), ZoneId.of("Europe/Istanbul"), Instant.parse("2026-10-18T22:00:00Z")), json.createObjectNode()).ready()).isTrue();
        assertThat(engine.evaluate(d, new RuleEvaluator.Context(c.resources(), c.plants(), ZoneId.of("Europe/Istanbul"), Instant.parse("2026-10-19T01:00:00Z")), json.createObjectNode()).ready()).isFalse();
    }
    @Test void duplicateDstHourHasOneStableScheduleKeyAndChangeDoesNotFireAtStartup() throws Exception {
        var d = new Definition(1, "Таймер", "ROOM", 1, node("{\"type\":\"schedule\",\"at\":\"02:30\"}"), null, rule(null).actions(), 60);
        var c = context(at, 25, at); var state = json.createObjectNode();
        var first = engine.evaluate(d, new RuleEvaluator.Context(c.resources(), c.plants(), ZoneId.of("Europe/Berlin"), Instant.parse("2026-10-25T00:30:00Z")), state);
        var second = engine.evaluate(d, new RuleEvaluator.Context(c.resources(), c.plants(), ZoneId.of("Europe/Berlin"), Instant.parse("2026-10-25T01:30:00Z")), state);
        assertThat(first.key()).isEqualTo(second.key()).isNotNull();
        d = new Definition(1, "Датчик", "ROOM", 1, node("{\"type\":\"change\",\"resourceId\":1,\"maxAgeSeconds\":60}"), null, rule(null).actions(), 60);
        state = json.createObjectNode();
        assertThat(engine.evaluate(d, context(at, 25, at), state).key()).isNull();
        assertThat(engine.evaluate(d, context(at.plusSeconds(1), 26, at.plusSeconds(1)), state).ready()).isTrue();
    }
    @Test void arbitraryCodeUnknownFieldsAndForeignResourcesAreRejected() throws Exception {
        var base = rule(null);
        for (String action : List.of("{\"type\":\"exec\",\"code\":\"system()\"}", "{\"type\":\"notify\",\"text\":\"x\",\"url\":\"https://example.com\"}", "{\"type\":\"set\",\"resourceId\":99,\"value\":\"ON\"}", "{\"type\":\"delay\",\"seconds\":86401}")) {
            var d = new Definition(1, base.name(), "ROOM", 1, base.trigger(), null, List.of(node(action)), 60);
            assertThatThrownBy(() -> engine.validate(d, context(at, 25, at))).isInstanceOf(DomainException.class);
        }
        var tooDeep = node("{\"type\":\"stage\",\"plantId\":8,\"stage\":\"flowering\"}");
        for (int i = 0; i < 7; i++) tooDeep = json.createObjectNode().put("type", "not").set("condition", tooDeep);
        var deep = rule(tooDeep);
        assertThatThrownBy(() -> engine.validate(deep, context(at, 25, at))).isInstanceOf(DomainException.class);
    }

    Definition modern(String trigger, String actions) throws Exception {
        return new Definition(2, "Полив", "ROOM", 1, node(trigger), null, Arrays.asList(json.readValue(actions, JsonNode[].class)), 60);
    }
    @Test void twoDayCalendarKeepsFirstDateAndSkipsLateSlotsUnlessExplicitlyRequested() throws Exception {
        var d = modern("{\"type\":\"calendar\",\"every\":2,\"unit\":\"day\",\"startDate\":\"2026-10-19\",\"at\":\"16:00\",\"timezone\":\"Europe/Moscow\"}", "[{\"type\":\"notify\",\"text\":\"Осмотр\"}]");
        var before = context(Instant.parse("2026-10-19T12:00:00Z"), 25, at);
        engine.validate(d, before);
        assertThat(engine.evaluate(d, before, json.createObjectNode()).key()).isNull();
        assertThat(engine.timing(d, before).nextRuns().stream().map(r -> r.at().toString()))
                .containsExactly("2026-10-19T13:00:00Z", "2026-10-21T13:00:00Z", "2026-10-23T13:00:00Z");
        assertThat(engine.evaluate(d, context(Instant.parse("2026-10-19T13:00:10Z"), 25, at), json.createObjectNode()).ready()).isTrue();
        assertThat(engine.evaluate(d, context(Instant.parse("2026-10-20T13:00:00Z"), 25, at), json.createObjectNode()).ready()).isFalse();
        assertThat(engine.evaluate(d, context(Instant.parse("2026-10-21T13:01:31Z"), 25, at), json.createObjectNode()).ready()).isFalse();
        ((com.fasterxml.jackson.databind.node.ObjectNode)d.trigger()).put("misfire", "run_once");
        assertThat(engine.evaluate(d, context(Instant.parse("2026-10-21T14:00:00Z"), 25, at), json.createObjectNode()).key()).contains("2026-10-21");
    }
    @Test void calendarAndExactHoursHaveDifferentDstMeaning() throws Exception {
        var calendar = modern("{\"type\":\"calendar\",\"every\":2,\"unit\":\"day\",\"startDate\":\"2026-10-24\",\"at\":\"09:00\",\"timezone\":\"Europe/Berlin\"}", "[{\"type\":\"notify\",\"text\":\"Осмотр\"}]");
        var exact = modern("{\"type\":\"interval\",\"seconds\":172800,\"anchor\":\"2026-10-24T07:00:00Z\"}", "[{\"type\":\"notify\",\"text\":\"Осмотр\"}]");
        var c = context(Instant.parse("2026-10-24T06:00:00Z"), 25, at);
        engine.validate(exact, c); engine.validate(calendar, c);
        assertThat(engine.timing(calendar, c).nextRuns().get(1).at()).isEqualTo(Instant.parse("2026-10-26T08:00:00Z"));
        assertThat(engine.timing(exact, c).nextRuns().get(1).at()).isEqualTo(Instant.parse("2026-10-26T07:00:00Z"));
    }
    @Test void pulsePlanShowsEightActiveMinutesAndEighteenElapsedMinutesWithoutRelaxingContinuousLimit() throws Exception {
        var d = modern("{\"type\":\"interval\",\"seconds\":172800,\"anchor\":\"2026-10-19T13:00:00Z\"}",
                "[{\"type\":\"water\",\"resourceId\":2,\"durationSeconds\":480,\"pulse\":{\"runSeconds\":180,\"pauseSeconds\":300}}]");
        var c = context(at, 25, at);
        var pump = new ResourceBinding(2, "ROOM", 1, "WATER_PUMP", "NATIVE", null, 1, null, null, null, null, null, null, null,
                LocalDateTime.ofInstant(at, ZoneOffset.UTC), "ONLINE", null, "Насос", true, null);
        c = new RuleEvaluator.Context(Map.of(2, pump), c.plants(), c.timezone(), c.now());
        engine.validate(d, c); var plan = engine.timing(d, c);
        assertThat(plan.activeWateringSeconds()).isEqualTo(480); assertThat(plan.cycleSeconds()).isEqualTo(1080);
        assertThat(plan.timeline().stream().map(s -> s.durationSeconds())).containsExactly(180L, 300L, 180L, 300L, 120L);
        var pulse = (com.fasterxml.jackson.databind.node.ObjectNode)d.actions().getFirst().get("pulse"); pulse.put("runSeconds", 301);
        var finalContext = c;
        assertThatThrownBy(() -> engine.validate(d, finalContext)).isInstanceOf(DomainException.class);
        pulse.put("runSeconds", 180); ((com.fasterxml.jackson.databind.node.ObjectNode)d.actions().getFirst()).remove("pulse");
        assertThatThrownBy(() -> engine.validate(d, finalContext)).isInstanceOf(DomainException.class);
    }
    @Test void longIntervalsDoNotAllowLongPausesAndSchemaUsesTheSameLimits() throws Exception {
        var d = modern("{\"type\":\"interval\",\"seconds\":604800,\"anchor\":\"2026-10-19T13:00:00Z\"}", "[{\"type\":\"delay\",\"seconds\":86401}]");
        assertThatThrownBy(() -> engine.validate(d, context(at, 25, at))).isInstanceOf(DomainException.class);
        var schema = json.valueToTree(engine.schema());
        assertThat(schema.path("version").asInt()).isEqualTo(3);
        assertThat(schema.path("triggers").get(1).path("seconds").path("maximum").asInt()).isEqualTo(31536000);
        assertThat(schema.path("limits").path("maxCycleSeconds").asInt()).isEqualTo(86400);
    }

    @Test void missingReportsDoNotRestartTheThirtyMinutePeriodAfterRecovery() throws Exception {
        var d = new Definition(3, "Обдув при свете", "ROOM", 1,
                node("{\"type\":\"repeat_while\",\"seconds\":1800,\"first\":\"immediate\",\"onConditionLoss\":\"release\"}"),
                node("{\"type\":\"sensor\",\"resourceId\":1,\"op\":\"eq\",\"value\":\"ON\",\"maxAgeSeconds\":120}"),
                rule(null).actions(), 60);
        var state = json.createObjectNode();
        assertThat(engine.evaluate(d, context(at, "ON", at), state).key()).isEqualTo("repeat:1:0");
        state.put("lastStarted", at.getEpochSecond());
        assertThat(engine.evaluate(d, context(at.plusSeconds(121), "ON", at), state).ready()).isFalse();
        state = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(state.toString());
        var resumed = engine.evaluate(d, context(at.plusSeconds(240), "ON", at.plusSeconds(240)), state);
        assertThat(resumed.ready()).isFalse();
        assertThat(state.path("repeatAnchor").asLong()).isEqualTo(at.getEpochSecond());
        assertThat(state.path("repeatGeneration").asLong()).isEqualTo(1);
        assertThat(engine.evaluate(d, context(at.plusSeconds(1800), "ON", at.plusSeconds(1800)), state).key())
                .isEqualTo("repeat:1:1");
        assertThat(engine.evaluate(d, context(at.plusSeconds(3600), "ON", at.plusSeconds(1800)), state).ready()).isFalse();
        assertThat(engine.evaluate(d, context(at.plusSeconds(4000), "ON", at.plusSeconds(4000)), state).ready()).isFalse();
        assertThat(engine.evaluate(d, context(at.plusSeconds(5400), "ON", at.plusSeconds(5400)), state).key())
                .isEqualTo("repeat:1:3");
        assertThat(engine.evaluate(d, context(at.plusSeconds(5410), "OFF", at.plusSeconds(5410)), state).ready()).isFalse();
        assertThat(engine.evaluate(d, context(at.plusSeconds(5420), "ON", at.plusSeconds(5420)), state).key())
                .isEqualTo("repeat:2:0");
    }
}
