package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.automation.contract.AutomationData.*;
import ru.growerhub.backend.automation.contract.ControlData.*;
import ru.growerhub.backend.automation.jpa.*;
import ru.growerhub.backend.common.config.automation.ControlSettings;
import ru.growerhub.backend.common.contract.*;
import ru.growerhub.backend.user.UserFacade;
import ru.growerhub.backend.zigbee.ZigbeeFacade;
import ru.growerhub.backend.zigbee.contract.ZigbeeControlObservation;

@Service
public class ControlService {
    private final ControlDemandRepository demands;
    private final ControlChannelRepository channels;
    private final AutomationScenarioConfigRepository configs;
    private final AutomationScenarioStateRepository scenarioStates;
    private final RuleRepository rules;
    private final AutomationActionLogRepository actionLogs;
    private final AutomationResourceBindingRepository bindings;
    private final ControlSettings settings;
    private final FarmExecutionService execution;
    private final UserFacade users;
    private final ZigbeeFacade zigbee;
    private final ObjectProvider<AutomationFacade> automation;
    private final ObjectMapper json;
    private final Clock clock;

    public ControlService(ControlDemandRepository demands, ControlChannelRepository channels,
            AutomationScenarioConfigRepository configs, AutomationScenarioStateRepository scenarioStates,
            RuleRepository rules, AutomationActionLogRepository actionLogs, AutomationResourceBindingRepository bindings,
            ControlSettings settings, UserFacade users, ZigbeeFacade zigbee,
            ObjectProvider<AutomationFacade> automation, ObjectMapper json, Clock clock, FarmExecutionService execution) {
        this.demands = demands; this.channels = channels; this.configs = configs; this.scenarioStates = scenarioStates;
        this.rules = rules; this.actionLogs = actionLogs; this.bindings = bindings;
        this.settings = settings; this.users = users; this.zigbee = zigbee;
        this.automation = automation; this.json = json; this.clock = clock;
        this.execution = execution;
    }
    private record Snapshot(Map<Integer, ResourceBinding> resources, Map<Integer, Boolean> enabled) {}
    private static final Set<String> LIVE = Set.of("pending", "active", "blocked");
    private static final Comparator<ControlDemandEntity> ORDER = Comparator.<ControlDemandEntity>comparingInt(d -> d.priority)
            .reversed().thenComparing(d -> d.createdAt).thenComparing(d -> d.sourceKey).thenComparing(d -> d.id);

    public List<Status> list(AuthenticatedUser user) {
        var snapshot = snapshot(user);
        var warnings = automation.getObject().controlInputWarnings(user);
        var sources = automation.getObject().configuredControlSources(user);
        return snapshot.resources.values().stream().filter(this::switchChannel)
                .sorted(Comparator.comparing(ResourceBinding::id)).map(r -> status(r, user, warnings.getOrDefault(r.id(), Map.of()), sources.getOrDefault(r.id(), List.of()))).toList();
    }
    public Status get(Integer resourceId, AuthenticatedUser user) { return status(resource(resourceId, user), user); }
    public boolean awaitingHardware(AuthenticatedUser user, Set<Integer> resources) {
        return channels.findByUserId(user.id()).stream().anyMatch(c -> resources.contains(c.resourceId)
                && Set.of("dispatching","awaiting").contains(c.status));
    }
    public Status savePolicy(Integer resourceId, Policy request, AuthenticatedUser user) {
        lock(user); var r = resource(resourceId, user); var before = policy(r);
        if (request == null || request.revision() != before.revision() || !Objects.equals(request.bindingToken(), before.bindingToken())) throw conflict();
        if (!Set.of("ON", "OFF").contains(Objects.requireNonNullElse(request.baseline(), ""))
                || !Set.of("ON", "OFF").contains(Objects.requireNonNullElse(request.emergency(), ""))) throw bad("Выберите включение или выключение для обоих режимов");
        var row = configs.findByScopeTypeAndScopeIdAndScenarioType("RESOURCE", resourceId, "CONTROL_POLICY")
                .orElseGet(() -> AutomationScenarioConfigEntity.create("RESOURCE", resourceId, "CONTROL_POLICY", now()));
        row.setEnabled(true); row.setUpdatedAt(now());
        row.setConfigJson(write(new Policy(before.revision() + 1, binding(r), request.baseline(), request.emergency())));
        configs.saveAndFlush(row); reconcile(user); return status(r, user);
    }
    Policy settingsPolicy(ResourceBinding binding) { return switchChannel(binding) ? policy(binding) : null; }
    private Policy policy(ResourceBinding r) {
        var row = configs.findByScopeTypeAndScopeIdAndScenarioType("RESOURCE", r.id(), "CONTROL_POLICY").orElse(null);
        if (row != null) try {
            var saved = json.readValue(row.getConfigJson(), Policy.class);
            if (Objects.equals(saved.bindingToken(), binding(r))) return saved;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) { throw new IllegalStateException("Invalid control policy", ex); }
        return new Policy(0, binding(r), "OFF", "OFF");
    }
    public Status manual(Integer resourceId, Manual request, AuthenticatedUser user) {
        lock(user); var r = resource(resourceId, user);
        if (request == null || request.requestId() == null || request.ttlSeconds() == null) throw bad("Укажите команду, срок и идентификатор запроса");
        ttl(request.ttlSeconds()); String value = value(r, request.value());
        String sourceKey = "manual:" + request.requestId();
        var repeated = demands.findByUserIdAndSourceKey(user.id(), sourceKey).orElse(null);
        if (repeated != null) {
            if (!Objects.equals(repeated.resourceId, resourceId) || !same(read(repeated.valueJson), value)
                    || !Objects.equals(repeated.durationSeconds, request.ttlSeconds())) throw conflict();
            return status(r, user);
        }
        if (!r.ready()) throw bad("Устройство сейчас недоступно");
        for (var old : demands.findByUserIdAndTargetKeyAndStatusIn(user.id(), target(r), LIVE))
            if ("manual".equals(old.sourceType)) release(old, "Заменено новой ручной командой");
        add(r, user, "manual", request.requestId().toString(), sourceKey, "Ручное управление",
                "Временная команда пользователя", settings.manualPriority(), value, request.ttlSeconds(), "manual", null, null);
        reconcile(user); return status(r, user);
    }
    public Status releaseManual(Integer resourceId, UUID demandId, int revision, AuthenticatedUser user) {
        lock(user); var r = resource(resourceId, user);
        var demand = demands.findById(demandId).filter(d -> user.id().equals(d.userId) && r.id().equals(d.resourceId)
                && "manual".equals(d.sourceType)).orElseThrow(() -> new DomainException("not_found", "Ручная команда не найдена"));
        if (demand.revision != revision) throw conflict();
        if (LIVE.contains(demand.status) || "error".equals(demand.status)) release(demand, "Ручное управление отменено");
        channels.findByUserIdAndTargetKey(user.id(), target(r)).filter(c -> Objects.equals(c.winnerId, demand.id)).ifPresent(this::idle);
        reconcile(user); return status(r, user);
    }
    public UUID ruleHold(ResourceBinding r, AuthenticatedUser user, UUID ruleId, String name,
            String executionKey, Object requested, int duration, int priority, String fingerprint) {
        lock(user); ttl(duration); rulePriority(priority); String value = value(r, requested);
        var existing = demands.findByUserIdAndSourceKey(user.id(), executionKey).orElse(null);
        if (existing != null) return existing.id;
        return add(r, user, "rule", ruleId.toString(), executionKey, name, "Временное удержание по правилу",
                priority, value, duration, "hold", fingerprint, now().plusSeconds(settings.pendingTtlSeconds())).id;
    }
    public UUID legacy(ResourceBinding r, AuthenticatedUser user, UUID ruleId, String name, String executionKey, Object requested, String fingerprint) {
        lock(user); String value = value(r, requested);
        var old = demands.findByUserIdAndSourceKey(user.id(), executionKey).orElse(null);
        if (old != null) return old.id;
        for (var demand : demands.currentForTarget(user.id(), target(r), LIVE))
            if ("legacy".equals(demand.kind) || demand.sourceKey.equals("setpoint:" + target(r))) release(demand, "Следующая команда правила");
        return add(r, user, "rule", ruleId.toString(), executionKey, name, "Команда пользовательского правила",
                settings.legacyPriority(), value, null, "legacy", fingerprint, null).id;
    }
    public void scenario(Integer resourceId, AuthenticatedUser user, String sourceId, String name,
            String reason, Object requested, String fingerprint) {
        lock(user); var r = resource(resourceId, user); String value = value(r, requested);
        String key = "scenario:" + sourceId + ":" + target(r);
        var demand = demands.findByUserIdAndSourceKey(user.id(), key).orElse(null);
        if (demand != null && LIVE.contains(demand.status) && same(read(demand.valueJson), value)
                && Objects.equals(demand.bindingFingerprint, binding(r)) && Objects.equals(demand.sourceFingerprint, fingerprint)) {
            demand.validUntil = now().plusSeconds(settings.baselineTtlSeconds()); demand.reason = reason; demands.save(demand); return;
        }
        if (demand != null && "error".equals(demand.status) && same(read(demand.valueJson), value)
                && Objects.equals(demand.bindingFingerprint, binding(r)) && Objects.equals(demand.sourceFingerprint, fingerprint)) {
            demand.validUntil = now().plusSeconds(settings.baselineTtlSeconds());
            demand.reason = reason;
            var observed = observation(r, user);
            // Oshibka ne otmenyaet zhelaemoe sostoyanie. Novaya komanda nuzhdaetsya v novom zhivom fakte.
            if (!fresh(observed) || demand.ackDeadlineAt == null || !observed.observedAt().isAfter(demand.ackDeadlineAt)) {
                demands.save(demand); return;
            }
        }
        if (demand != null) {
            demand.revision++; demand.valueJson = write(value); demand.status = "pending"; demand.error = null;
            demand.resourceId = r.id(); demand.targetKey = target(r); demand.bindingFingerprint = binding(r);
            demand.sourceFingerprint = fingerprint; demand.reason = reason; demand.requestedAt = now();
            demand.confirmedAt = null; demand.expiresAt = null;
            demand.validUntil = now().plusSeconds(settings.baselineTtlSeconds());
            demand.ackDeadlineAt = now().plusSeconds(settings.ackSeconds()); demands.save(demand);
        } else add(r, user, "scenario", sourceId, key, name, reason, settings.scenarioPriority(), value,
                null, "baseline", fingerprint, now().plusSeconds(settings.baselineTtlSeconds()));
    }
    public void releaseRule(Integer userId, UUID ruleId, String reason) {
        for (var d : demands.findByUserIdAndStatusIn(userId, LIVE)) if ("rule".equals(d.sourceType)
                && ruleId.toString().equals(d.sourceId)) release(d, reason);
    }
    public void releaseScenario(Integer resourceId, AuthenticatedUser user, String sourceId, String reason) {
        if (resourceId == null) return;
        for (var d : demands.currentForOwner(user.id(), LIVE)) if ("scenario".equals(d.sourceType)
                && sourceId.equals(d.sourceId) && resourceId.equals(d.resourceId)) release(d, reason);
    }
    public Demand demand(UUID id, AuthenticatedUser user) {
        var d = demands.findById(id).filter(v -> user.id().equals(v.userId)).orElseThrow(() -> new DomainException("not_found", "Требование не найдено"));
        return view(d, null);
    }
    public Demand findExecution(String key, AuthenticatedUser user) { return demands.findByUserIdAndSourceKey(user.id(), key).map(d -> view(d, null)).orElse(null); }
    public List<Integer> ownersDue() {
        return Stream.concat(demands.currentOwners(LIVE).stream(),
                channels.findByStatusIn(Set.of("pending", "dispatching", "awaiting", "confirmed")).stream().map(c -> c.userId)).distinct().sorted().toList();
    }
    public void reconcile(Integer owner) {
        var user = principal(owner);
        if (user != null) { lock(user); reconcile(user); }
        else if (users.getAuthUser(owner) == null && !users.isDemoOwner(owner)) { channels.deleteByUserId(owner); demands.deleteByUserId(owner); }
    }
    public void maintain() {
        var cutoff = now().minusDays(settings.retentionDays());
        var candidates = demands.cleanupCandidates(LIVE, cutoff,
                org.springframework.data.domain.PageRequest.of(0, settings.cleanupBatch()));
        for (var owner : candidates.stream().map(ControlDemandRepository.CleanupCandidate::getUserId).distinct().toList()) {
            if (users.isDemoOwner(owner)) users.lockDemoOwner(owner);
            else if (users.getAuthUser(owner) != null && users.getAuthUser(owner).active()) users.lockAccount(owner);
            else continue;
            for (var candidate : candidates) if (owner.equals(candidate.getUserId())) {
                var demand = demands.findById(candidate.getId()).orElse(null);
                if (demand == null || LIVE.contains(demand.status) || !demand.requestedAt.isBefore(cutoff)
                        || current(demand) && (demand.validUntil == null || demand.validUntil.isAfter(now()))) continue;
                for (var channel : channels.findByUserId(owner)) if (Objects.equals(channel.winnerId, demand.id)) idle(channel);
                demands.delete(demand);
            }
            // Odna arenda akkaunta za tranzakciyu ne sozdajot obratnyj porjadok blokirovok worker.
            break;
        }
    }
    private void reconcile(AuthenticatedUser user) {
        var snapshot = snapshot(user);
        var warnings = automation.getObject().controlInputWarnings(user);
        var all = demands.currentForOwner(user.id(), LIVE);
        for (var d : all) {
            var r = snapshot.resources.get(d.resourceId);
            if (r!=null && !execution.mayRunScope(r.scopeType(),r.scopeId())) continue;
            if (isPolicy(d) && r != null && switchChannel(r) && Objects.equals(d.bindingFingerprint, binding(r))) continue;
            // Arenda ogranichena dlya otkata staroj versii; novyj worker vosstanavlivaet yavnuju cel iz BD.
            if ("rule".equals(d.sourceType) && "baseline".equals(d.kind) && r != null && switchChannel(r)
                    && Objects.equals(d.bindingFingerprint, binding(r)) && snapshot.enabled.getOrDefault(r.id(), false) && sourceValid(d))
                persistent(r, user, d.sourceType, d.sourceId, d.sourceKey, d.sourceName, d.reason, d.priority, read(d.valueJson), d.sourceFingerprint);
            String issue = r == null || !switchChannel(r) || !Objects.equals(d.bindingFingerprint, binding(r)) ? "Назначение оборудования изменилось"
                    : !Set.of("manual", "baseline").contains(d.sourceType) && !snapshot.enabled.getOrDefault(d.resourceId, false) ? "Ферма или теплица выключена"
                    : d.expiresAt != null && !d.expiresAt.isAfter(now()) ? d.interrupted ? "Срок закончился: удержание было прервано другим управлением" : "Срок удержания закончился"
                    : d.validUntil != null && !d.validUntil.isAfter(now()) ? "Требование больше не подтверждено"
                    : !sourceValid(d) ? "Сценарий изменён или отключён" : null;
            if (issue != null) release(d, issue);
        }
        var targets = new LinkedHashMap<String, ResourceBinding>();
        snapshot.resources.values().stream().filter(this::switchChannel).forEach(r -> targets.put(target(r), r));
        for (var entry : targets.entrySet()) {
            var r = entry.getValue();
            if (!execution.mayRunScope(r.scopeType(),r.scopeId())) continue;
            var channel = channels.findByUserIdAndTargetKey(user.id(), entry.getKey()).orElse(null);
            boolean enabled = snapshot.enabled.getOrDefault(r.id(), false);
            var issues = enabled ? warnings.getOrDefault(r.id(), Map.of()) : Map.<String, String>of();
            var candidates = all.stream().filter(d -> current(d) && entry.getKey().equals(d.targetKey)
                    && !isPolicy(d) && !issues.containsKey(d.sourceId)).toList();
            // Proverka propavshego vhoda otnositsya k istochniku. Ruchnoj rezhim ne skryvaet avariyu.
            boolean emergency = !issues.isEmpty() && candidates.stream().noneMatch(d -> !"manual".equals(d.sourceType));
            var policy = policy(r);
            boolean keep = emergency && keepClimateFan(r, user, channel, policy, issues);
            var fallback = persistent(r, user, emergency ? "emergency" : "baseline", r.id().toString(), "policy:" + target(r),
                    emergency ? "Аварийный режим" : "Базовый режим",
                    !enabled ? "Ферма или теплица выключена" : keep ? "Обдув продолжается до свежих показаний"
                            : emergency ? warning(issues) : "Между действиями сценариев",
                    emergency ? settings.emergencyPriority() : 0,
                    value(r, !enabled ? "OFF" : keep ? "ON" : emergency ? policy.emergency() : policy.baseline()), write(policy));
            var live = Stream.concat(candidates.stream(), Stream.of(fallback)).sorted(ORDER).toList();
            var winner = live.getFirst();
            for (var d : live) {
                if (!d.id.equals(winner.id) && d.confirmedAt != null && "hold".equals(d.kind) && !same(read(d.valueJson), read(winner.valueJson))) {
                    d.interrupted = true; d.error = "Удержание прерывалось более приоритетным управлением; полный цикл не подтверждён";
                }
                if (!"error".equals(d.status)) {
                    d.status = d.id.equals(winner.id) ? d.confirmedAt == null ? "pending" : "active" : "blocked";
                    demands.save(d);
                }
            }
            if (channel == null) {
                channel = new ControlChannelEntity(); channel.id = UUID.randomUUID(); channel.userId = user.id();
                channel.resourceId = r.id(); channel.targetKey = entry.getKey();
            }
            boolean changed = !Objects.equals(channel.winnerId, winner.id) || !Objects.equals(channel.valueJson, winner.valueJson)
                    || !Objects.equals(channel.bindingFingerprint, binding(r)) || channel.revision == 0
                    || "error".equals(channel.status) && !"error".equals(winner.status);
            if (changed && keep && winner == fallback) {
                // Sohranyaem ishodnyj fakt, ne vklyuchaem ventilyator povtorno po staromu izmereniyu.
                channel.winnerId = winner.id; channel.revision++; channel.commandId = null;
                channel.dispatchAt = null; channel.requestedAt = winner.requestedAt;
                winner.confirmedAt = channel.confirmedAt; winner.status = "active";
            } else if (changed) prepare(channel, winner, r);
            if ("error".equals(winner.status)) {
                channel.status = "error"; channel.error = winner.error;
                channels.save(channel); continue;
            }
            var observation = observation(r, user);
            boolean matching = fresh(observation) && same(observation.value(), read(winner.valueJson));
            if (matching && ("pending".equals(channel.status)
                    || channel.dispatchAt != null && !observation.observedAt().isBefore(channel.dispatchAt))) {
                boolean firstConfirmation = !"confirmed".equals(channel.status);
                channel.status = "confirmed"; channel.confirmedAt = channel.dispatchAt == null ? now() : observation.observedAt(); channel.error = null;
                if (firstConfirmation && channel.dispatchAt != null) recordScenarioConfirmation(winner, r, channel.confirmedAt);
                if (winner.confirmedAt == null) {
                    winner.confirmedAt = channel.confirmedAt; winner.status = "active";
                    if (!"baseline".equals(winner.kind)) winner.validUntil = null;
                    if (winner.durationSeconds != null) winner.expiresAt = winner.confirmedAt.plusSeconds(winner.durationSeconds);
                    if ("legacy".equals(winner.kind)) {
                        winner.status = "released"; winner.reason = "Разовая команда подтверждена";
                        persistent(r, user, "rule", winner.sourceId, "setpoint:" + target(r), winner.sourceName,
                                "Состояние до следующей команды или отключения сценария", settings.legacyPriority(),
                                read(winner.valueJson), winner.sourceFingerprint);
                    }
                    demands.save(winner);
                }
            } else if ("confirmed".equals(channel.status) && fresh(observation) && !matching) {
                if ("hold".equals(winner.kind)) {
                    winner.interrupted = true; winner.error = "Фактическое состояние изменилось во время удержания; полный цикл не подтверждён"; demands.save(winner);
                }
                // Novoe zhivoe protivopolozhnoe sostoyanie razreshaet novoe soglasovanie, no ne prodlevaet TTL.
                prepare(channel, winner, r);
            } else if (!"confirmed".equals(channel.status) && channel.ackDeadlineAt != null && !channel.ackDeadlineAt.isAfter(now())) {
                channel.status = "error"; channel.error = "Устройство не подтвердило команду вовремя. Команда не повторена";
                winner.status = "error"; winner.error = channel.error; winner.ackDeadlineAt = channel.ackDeadlineAt; demands.save(winner);
            }
            channels.save(channel);
        }
        for (var channel : channels.findByUserId(user.id())) if (!targets.containsKey(channel.targetKey)) idle(channel);
    }
    private void recordScenarioConfirmation(ControlDemandEntity d, ResourceBinding r, LocalDateTime at) {
        if (!"scenario".equals(d.sourceType)) return;
        String[] source = d.sourceId.split(":");
        String prefix = switch (r.role()) { case "LIGHT_SWITCH" -> "LIGHT"; case "EXHAUST_SWITCH" -> "EXHAUST"; default -> "AC"; };
        String action = prefix + (same(read(d.valueJson), Objects.requireNonNullElse(r.onValue(), "ON")) ? "_ON" : "_OFF");
        actionLogs.save(AutomationActionLogEntity.create(source[0], Integer.valueOf(source[1]), source[2],
                bindings.getReferenceById(r.id()), action, d.reason, "confirmed", null, at));
        scenarioStates.findByScopeTypeAndScopeIdAndScenarioType(source[0], Integer.valueOf(source[1]), source[2]).ifPresent(state -> {
            if (state.getLastActionAt() == null || state.getLastActionAt().isBefore(at)) state.setLastActionAt(at);
            state.setUpdatedAt(now()); scenarioStates.save(state);
        });
    }
    public Step claim(Integer owner) {
        var user = principal(owner); if (user == null) return null; lock(user); reconcile(user);
        var resources = snapshot(user).resources;
        for (var channel : channels.findByUserId(owner).stream().sorted(Comparator.comparing(c -> c.targetKey)).toList()) {
            if (!"pending".equals(channel.status)) continue;
            var bound = resources.get(channel.resourceId);
            if (bound == null || !execution.mayRunScope(bound.scopeType(), bound.scopeId())) continue;
            var d = demands.findById(channel.winnerId).orElse(null);
            if (d == null || !LIVE.contains(d.status)) continue;
            channel.status = "dispatching"; channel.dispatchAt = now(); channel.ackDeadlineAt = now().plusSeconds(settings.ackSeconds());
            channels.saveAndFlush(channel);
            return new Step(channel.id, channel.revision, channel.commandId, user, channel.coordinatorId,
                    channel.ieeeAddress, channel.property, read(channel.valueJson));
        }
        return null;
    }
    public void execute(Step step) {
        lock(step.user()); reconcile(step.user()); var channel = channel(step);
        var r = resource(channel.resourceId, step.user());
        var d = demands.findById(channel.winnerId).orElseThrow(ControlService::conflict);
        if (!LIVE.contains(d.status) || !Objects.equals(channel.bindingFingerprint, binding(r)) || !sourceValid(d)
                || !r.ready() || !Set.of("manual", "baseline").contains(d.sourceType) && !snapshot(step.user()).enabled.getOrDefault(r.id(), false)
                || d.validUntil != null && !d.validUntil.isAfter(now())
                || d.expiresAt != null && !d.expiresAt.isAfter(now()) || !"dispatching".equals(channel.status)) throw conflict();
        zigbee.setDeviceProperty(step.user(), step.coordinatorId(), step.ieeeAddress(), step.property(), step.value());
    }
    public void finish(Step step, boolean success) {
        lock(step.user());
        var channel = channels.findById(step.channelId()).filter(c -> c.userId.equals(step.user().id())
                && c.revision == step.revision() && Objects.equals(c.commandId, step.commandId())).orElse(null);
        if (channel == null) return;
        if (!"dispatching".equals(channel.status)) return;
        channel.status = "awaiting";
        if (!success) channel.error = "Результат отправки неизвестен. Ожидает фактическое состояние без повторной команды";
        channels.save(channel);
    }
    private void prepare(ControlChannelEntity c, ControlDemandEntity d, ResourceBinding r) {
        c.resourceId = r.id(); c.bindingFingerprint = binding(r); c.coordinatorId = r.zigbeeCoordinatorId();
        c.ieeeAddress = r.zigbeeIeeeAddress(); c.property = r.commandProperty(); c.winnerId = d.id;
        c.revision++; c.commandId = UUID.randomUUID(); c.valueJson = d.valueJson; c.status = "pending";
        c.requestedAt = now(); c.ackDeadlineAt = now().plusSeconds(settings.ackSeconds()); c.dispatchAt = null; c.confirmedAt = null; c.error = null;
    }
    private void idle(ControlChannelEntity c) { c.status = "idle"; c.winnerId = null; c.commandId = null; c.error = null; channels.save(c); }
    private ControlChannelEntity channel(Step s) {
        return channels.findById(s.channelId()).filter(c -> c.userId.equals(s.user().id()) && c.revision == s.revision()
                && Objects.equals(c.commandId, s.commandId())).orElseThrow(ControlService::conflict);
    }
    private ControlDemandEntity add(ResourceBinding r, AuthenticatedUser user, String type, String sourceId, String key,
            String name, String reason, int priority, Object value, Integer duration, String kind, String fingerprint, LocalDateTime validUntil) {
        var d = new ControlDemandEntity(); d.id = UUID.randomUUID(); d.userId = user.id(); d.resourceId = r.id();
        d.targetKey = target(r); d.bindingFingerprint = binding(r); d.sourceType = type; d.sourceId = sourceId;
        d.sourceKey = key; d.sourceName = name; d.reason = reason; d.revision = 1; d.priority = priority;
        d.valueJson = write(value); d.kind = kind; d.status = "pending"; d.sourceFingerprint = fingerprint;
        d.requestedAt = now(); d.createdAt = now(); d.durationSeconds = duration; d.validUntil = validUntil;
        d.ackDeadlineAt = now().plusSeconds(settings.ackSeconds()); return demands.saveAndFlush(d);
    }
    private void release(ControlDemandEntity d, String reason) { d.status = "released"; d.reason = reason; demands.save(d); }
    private static boolean isPolicy(ControlDemandEntity d) {
        return "baseline".equals(d.sourceType) || "emergency".equals(d.sourceType);
    }
    private static String warning(Map<String, String> issues) {
        return issues.isEmpty() ? null : String.join(" · ", issues.values());
    }
    private boolean keepClimateFan(ResourceBinding r, AuthenticatedUser user, ControlChannelEntity channel,
            Policy policy, Map<String, String> issues) {
        if (!"EXHAUST_SWITCH".equals(r.role()) || policy.revision() != 0 || !r.ready()
                || channel == null || !"confirmed".equals(channel.status) || channel.confirmedAt == null
                || !Objects.equals(channel.bindingFingerprint, binding(r)) || channel.winnerId == null
                || !same(read(channel.valueJson), value(r, "ON"))) return false;
        var source = "BOX:" + r.scopeId() + ":BOX_CLIMATE";
        if (!issues.containsKey(source)) return false;
        var previous = demands.findById(channel.winnerId).orElse(null);
        if (previous == null || !("scenario".equals(previous.sourceType) && source.equals(previous.sourceId)
                || "emergency".equals(previous.sourceType) && write(policy).equals(previous.sourceFingerprint))) return false;
        var observed = observation(r, user);
        return observed == null || observed.observedAt() == null || observed.observedAt().isBefore(channel.confirmedAt)
                || observed.value() == null || same(observed.value(), value(r, "ON"));
    }
    private ControlDemandEntity persistent(ResourceBinding r, AuthenticatedUser user, String type, String sourceId, String key,
            String name, String reason, int priority, Object value, String fingerprint) {
        var d = demands.findByUserIdAndSourceKey(user.id(), key).orElse(null);
        if (d == null) return add(r, user, type, sourceId, key, name, reason, priority, value, null, "baseline", fingerprint, now().plusSeconds(settings.baselineTtlSeconds()));
        boolean unchanged = Objects.equals(d.bindingFingerprint, binding(r)) && Objects.equals(d.sourceFingerprint, fingerprint)
                && same(read(d.valueJson), value) && d.priority == priority && Objects.equals(d.sourceType, type) && Objects.equals(d.sourceId, sourceId);
        if (unchanged && current(d) && (d.validUntil == null || !d.validUntil.isAfter(now().plusSeconds(settings.baselineTtlSeconds() / 2)))) {
            d.validUntil = now().plusSeconds(settings.baselineTtlSeconds()); demands.save(d);
        }
        if (unchanged && "error".equals(d.status)) {
            var observed = observation(r, user);
            if (!fresh(observed) || d.ackDeadlineAt == null || !observed.observedAt().isAfter(d.ackDeadlineAt)) return d;
        } else if (unchanged && LIVE.contains(d.status)) {
            if (!Objects.equals(d.reason, reason)) { d.reason = reason; demands.save(d); }
            return d;
        }
        d.revision++; d.resourceId = r.id(); d.bindingFingerprint = binding(r); d.sourceFingerprint = fingerprint;
        d.sourceType = type; d.sourceId = sourceId; d.sourceName = name; d.reason = reason; d.priority = priority;
        d.valueJson = write(value); d.status = "pending"; d.error = null; d.requestedAt = now(); d.confirmedAt = null;
        d.expiresAt = null; d.validUntil = now().plusSeconds(settings.baselineTtlSeconds()); d.ackDeadlineAt = now().plusSeconds(settings.ackSeconds()); return demands.save(d);
    }
    private boolean current(ControlDemandEntity d) { return LIVE.contains(d.status) || "error".equals(d.status) && "baseline".equals(d.kind); }
    private boolean sourceValid(ControlDemandEntity d) {
        if ("rule".equals(d.sourceType)) {
            try {
                var row = rules.findById(UUID.fromString(d.sourceId)).orElse(null);
                if (row == null || !row.enabled || d.sourceFingerprint != null && !Integer.toString(row.revision).equals(d.sourceFingerprint)) return false;
                return !"hold".equals(d.kind) || automation.getObject().ruleControlConditionAllowed(row.id, row.revision, principal(d.userId), d.confirmedAt != null);
            }
            catch (RuntimeException ex) { return false; }
        }
        if (!"scenario".equals(d.sourceType)) return true;
        String[] key = d.sourceId.split(":"); if (key.length != 3) return false;
        try {
            var c = configs.findByScopeTypeAndScopeIdAndScenarioType(key[0], Integer.valueOf(key[1]), key[2]).orElse(null);
            var state = scenarioStates.findByScopeTypeAndScopeIdAndScenarioType(key[0], Integer.valueOf(key[1]), key[2]).orElse(null);
            return c != null && c.isEnabled() && scenarioFingerprint(c).equals(d.sourceFingerprint)
                    && (state == null || !Set.of("disabled", "unready", "stale").contains(state.getStatus()));
        } catch (RuntimeException ex) { return false; }
    }
    public String scenarioFingerprint(AutomationScenarioConfigEntity c) { return digest(c.getId() + ":" + c.isEnabled() + ":" + c.getConfigJson() + ":" + c.getUpdatedAt()); }
    private Status status(ResourceBinding r, AuthenticatedUser user) {
        return status(r, user, automation.getObject().controlInputWarnings(user).getOrDefault(r.id(), Map.of()));
    }
    private Status status(ResourceBinding r, AuthenticatedUser user, Map<String,String> warning) {
        return status(r, user, warning, automation.getObject().configuredControlSources(user).getOrDefault(r.id(), List.of()));
    }
    private Status status(ResourceBinding r, AuthenticatedUser user, Map<String,String> issues, List<Source> sources) {
        String warning = warning(issues);
        var all = demands.currentForTarget(user.id(), target(r), LIVE).stream().filter(d ->
                (d.expiresAt == null || d.expiresAt.isAfter(now())) && (d.validUntil == null || d.validUntil.isAfter(now()))
                        && !issues.containsKey(d.sourceId) && Objects.equals(d.bindingFingerprint, binding(r)) && sourceValid(d))
                .sorted(ORDER).toList();
        var channel = channels.findByUserIdAndTargetKey(user.id(), target(r)).orElse(null);
        var winner = all.isEmpty() ? channel != null && "error".equals(channel.status) && channel.winnerId != null
                ? demands.findById(channel.winnerId).filter(d -> user.id().equals(d.userId) && "error".equals(d.status)).orElse(null)
                : null : all.getFirst(); var observation = observation(r, user);
        boolean confirmed = winner != null && winner.confirmedAt != null && fresh(observation) && same(observation.value(), read(winner.valueJson));
        var error = winner != null && "error".equals(winner.status) ? winner.error
                : channel != null && (winner == null || Objects.equals(channel.winnerId, winner.id)) ? channel.error : null;
        return new Status(r.id(), winner == null ? null : winner.sourceType, winner == null ? null : winner.sourceId,
                winner == null ? null : winner.sourceName, winner == null ? null : winner.reason,
                winner == null ? null : winner.priority, winner == null ? null : read(winner.valueJson),
                winner == null ? null : winner.requestedAt, winner == null ? null : winner.confirmedAt,
                winner == null ? null : winner.expiresAt, winner == null ? 0 : remaining(winner),
                winner == null ? error == null ? "idle" : "error" : "error".equals(winner.status) ? "error" : confirmed ? "active" : "pending",
                observation == null ? null : observation.value(), observation == null ? null : observation.observedAt(), confirmed, error,
                (all.isEmpty() && winner != null ? List.of(winner) : all).stream().map(d -> view(d, winner)).toList(), policy(r), warning, sources,
                winner == null ? "Нет актуальных требований" : all.size() < 2 ? "Единственное актуальное требование"
                        : all.stream().filter(d -> d.priority == winner.priority).count() > 1
                        ? "Приоритет равен: выбран более ранний источник; при совпадении времени — устойчивый ключ"
                        : "Наибольший приоритет среди актуальных требований");
    }
    private Demand view(ControlDemandEntity d, ControlDemandEntity winner) {
        String status = winner != null && !winner.id.equals(d.id) && !"error".equals(d.status) ? "blocked" : d.status;
        return new Demand(d.id, d.revision, d.sourceType, d.sourceId, d.sourceName, d.reason, d.priority, read(d.valueJson),
                d.requestedAt, d.confirmedAt, d.expiresAt, remaining(d), status, d.error);
    }
    private long remaining(ControlDemandEntity d) { return d.expiresAt == null ? 0 : Math.max(0, Duration.between(now(), d.expiresAt).getSeconds()); }
    private ZigbeeControlObservation observation(ResourceBinding r, AuthenticatedUser user) {
        try { return zigbee.controlObservation(user, r.zigbeeCoordinatorId(), r.zigbeeIeeeAddress(), r.commandProperty()); }
        catch (DomainException ex) { return null; }
    }
    private boolean fresh(ZigbeeControlObservation o) { return o != null && o.online() && o.value() != null && o.observedAt() != null
            && !o.observedAt().isAfter(now()) && !o.observedAt().isBefore(now().minusSeconds(settings.freshnessSeconds())); }
    public ResourceBinding resource(Integer id, AuthenticatedUser user) {
        var r = snapshot(user).resources.get(id);
        if (r == null || !switchChannel(r)) throw new DomainException("not_found", "Канал управления не найден"); return r;
    }
    private Snapshot snapshot(AuthenticatedUser user) {
        require(user); var result = new HashMap<Integer, ResourceBinding>(); var enabled = new HashMap<Integer, Boolean>();
        for (var f : automation.getObject().getFarmsOverview(user).farms()) {
            for (var r : f.slots()) { result.put(r.id(), r); enabled.put(r.id(), f.enabled()); }
            for (var g : f.greenhouses()) for (var r : g.slots()) { result.put(r.id(), r); enabled.put(r.id(), f.enabled() && g.enabled()); }
        }
        return new Snapshot(result, enabled);
    }
    public boolean switchChannel(ResourceBinding r) { return r != null && Set.of("LIGHT_SWITCH", "EXHAUST_SWITCH", "AC_SWITCH").contains(r.role())
            && r.zigbeeCoordinatorId() != null && r.zigbeeIeeeAddress() != null && r.commandProperty() != null; }
    private String value(ResourceBinding r, Object value) {
        if (value == null) throw bad("Выберите включение или выключение");
        String v = String.valueOf(value), on = Objects.requireNonNullElse(r.onValue(), "ON"), off = Objects.requireNonNullElse(r.offValue(), "OFF");
        if (v.equalsIgnoreCase(on) || v.equalsIgnoreCase("ON")) return on;
        if (v.equalsIgnoreCase(off) || v.equalsIgnoreCase("OFF")) return off;
        throw bad("Значение не поддерживается этим каналом");
    }
    public void ttl(int seconds) { if (seconds < settings.minTtlSeconds() || seconds > settings.maxTtlSeconds()) throw bad("Срок удержания: от " + settings.minTtlSeconds() + " до " + settings.maxTtlSeconds() + " секунд"); }
    public void rulePriority(int priority) { if (priority < settings.minRulePriority() || priority > settings.maxRulePriority()) throw bad("Приоритет: от " + settings.minRulePriority() + " до " + settings.maxRulePriority()); }
    public int defaultManualTtlSeconds() { return settings.defaultManualTtlSeconds(); }
    public Object normalizeValue(ResourceBinding r, Object requested) { return value(r, requested); }
    public int scenarioPriority() { return settings.scenarioPriority(); }
    private String target(ResourceBinding r) { return digest(r.zigbeeCoordinatorId() + ":" + r.zigbeeIeeeAddress() + ":" + r.commandProperty()); }
    private String binding(ResourceBinding r) { return digest(r.id() + ":" + r.scopeType() + ":" + r.scopeId() + ":" + r.role() + ":" + target(r) + ":" + r.onValue() + ":" + r.offValue()); }
    private String digest(String value) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); } catch (Exception ex) { throw new IllegalStateException(ex); } }
    private String write(Object value) { try { return json.writeValueAsString(value); } catch (Exception ex) { throw bad("Неверная команда"); } }
    private Object read(String value) { try { return json.readValue(value, Object.class); } catch (Exception ex) { throw bad("Неверная команда"); } }
    private boolean same(Object a, Object b) { return a != null && b != null && String.valueOf(a).equalsIgnoreCase(String.valueOf(b)); }
    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    private AuthenticatedUser principal(Integer owner) { if (users.isDemoOwner(owner)) return new AuthenticatedUser(owner, "demo"); var u = users.getAuthUser(owner); return u == null || !u.active() ? null : new AuthenticatedUser(owner, u.role()); }
    private void require(AuthenticatedUser user) { if (user == null || user.id() == null) throw new DomainException("unauthorized", "Войдите в аккаунт"); }
    private void lock(AuthenticatedUser user) { require(user); if (user.isDemo()) users.lockDemoOwner(user.id()); else users.lockAccount(user.id()); }
    private static DomainException bad(String message) { return new DomainException("unprocessable", message); }
    private static DomainException conflict() { return new DomainException("conflict", "Команда изменилась. Обновите страницу"); }
}
