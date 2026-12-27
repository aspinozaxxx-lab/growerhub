package ru.growerhub.backend.zigbee;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.hibernate.query.TypedParameterValue;
import org.hibernate.type.StandardBasicTypes;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.growerhub.backend.common.config.ZigbeeSettings;
import ru.growerhub.backend.common.config.mqtt.MqttTopicSettings;
import ru.growerhub.backend.common.config.zigbee.ZigbeeHistorySettings;
import ru.growerhub.backend.common.config.zigbee.ZigbeeSelfServiceSettings;
import ru.growerhub.backend.common.config.zigbee.PushokSettings;
import ru.growerhub.backend.zigbee.contract.PushokConnection;
import ru.growerhub.backend.zigbee.contract.PushokCredentialGateway;
import ru.growerhub.backend.zigbee.jpa.PushokConnectionEntity;
import ru.growerhub.backend.zigbee.jpa.PushokConnectionRepository;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.zigbee.contract.ZigbeeBridgeData;
import ru.growerhub.backend.zigbee.contract.ZigbeeBrokerCredentialGateway;
import ru.growerhub.backend.zigbee.contract.ZigbeeCommandGateway;
import ru.growerhub.backend.zigbee.contract.ZigbeeCommandPublishResult;
import ru.growerhub.backend.zigbee.contract.ZigbeeCommandResponseData;
import ru.growerhub.backend.zigbee.contract.ZigbeeCoordinatorData;
import ru.growerhub.backend.zigbee.contract.ZigbeeCoordinatorCreated;
import ru.growerhub.backend.zigbee.contract.ZigbeeCoordinatorSetup;
import ru.growerhub.backend.zigbee.contract.ZigbeeCoordinatorStatus;
import ru.growerhub.backend.zigbee.contract.ZigbeeCoordinatorSummary;
import ru.growerhub.backend.zigbee.contract.ZigbeeDeviceData;
import ru.growerhub.backend.zigbee.contract.ZigbeeFeatureData;
import ru.growerhub.backend.zigbee.contract.ZigbeeHistoryPoint;
import ru.growerhub.backend.zigbee.contract.ZigbeeMqttSnapshotMessage;
import ru.growerhub.backend.zigbee.contract.ZigbeeMqttMessageType;
import ru.growerhub.backend.zigbee.contract.ZigbeeOverviewData;
import ru.growerhub.backend.zigbee.contract.ZigbeeOwnedDeviceData;
import ru.growerhub.backend.zigbee.contract.ZigbeePowerStatistics;
import ru.growerhub.backend.zigbee.contract.ZigbeePairing;
import ru.growerhub.backend.zigbee.contract.ZigbeeProductAnalytics;
import ru.growerhub.backend.zigbee.jpa.ZigbeeBridgeSnapshotEntity;
import ru.growerhub.backend.zigbee.jpa.ZigbeeBridgeSnapshotRepository;
import ru.growerhub.backend.zigbee.jpa.ZigbeeCommandResponseSnapshotEntity;
import ru.growerhub.backend.zigbee.jpa.ZigbeeCommandResponseSnapshotRepository;
import ru.growerhub.backend.zigbee.jpa.ZigbeeCoordinatorEntity;
import ru.growerhub.backend.zigbee.jpa.ZigbeeCoordinatorRepository;
import ru.growerhub.backend.zigbee.jpa.ZigbeeDevicePropertyReadingEntity;
import ru.growerhub.backend.zigbee.jpa.ZigbeeDevicePropertyReadingRepository;
import ru.growerhub.backend.zigbee.jpa.ZigbeeDeviceSnapshotEntity;
import ru.growerhub.backend.zigbee.jpa.ZigbeeDeviceSnapshotRepository;
import ru.growerhub.backend.zigbee.jpa.ZigbeeDeviceStateEventEntity;
import ru.growerhub.backend.zigbee.jpa.ZigbeeDeviceStateEventRepository;

@Service
public class ZigbeeFacade {
    private static final Logger logger = LoggerFactory.getLogger(ZigbeeFacade.class);
    private static final int ACCESS_STATE = 0b001;
    private static final int ACCESS_SET = 0b010;
    private static final String DEVICE_IMAGE_BASE_URL = "https://www.zigbee2mqtt.io/images/devices/";
    private static final int LEGACY_COORDINATOR_ID = 1;
    private static final UUID LEGACY_COORDINATOR_PUBLIC_ID = UUID.fromString(
            "00000000-0000-0000-0000-000000000001"
    );
    private static final Set<Integer> POWER_STATISTICS_HOURS = Set.of(1, 24, 168, 720);

    private final ZigbeeBridgeSnapshotRepository bridgeRepository;
    private final ZigbeeDeviceSnapshotRepository deviceRepository;
    private final ZigbeeCommandResponseSnapshotRepository commandResponseRepository;
    private final ZigbeeDeviceStateEventRepository stateEventRepository;
    private final ZigbeeDevicePropertyReadingRepository propertyReadingRepository;
    private final ZigbeeCoordinatorRepository coordinatorRepository;
    private final ZigbeeCommandGateway commandGateway;
    private final ZigbeeBrokerCredentialGateway brokerCredentialGateway;
    private final ZigbeeSettings zigbeeSettings;
    private final ZigbeeHistorySettings historySettings;
    private final ZigbeeSelfServiceSettings selfServiceSettings;
    private final MqttTopicSettings topicSettings;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final EntityManager entityManager;
    private final ru.growerhub.backend.user.UserFacade userFacade;
    private final SecureRandom secureRandom = new SecureRandom();
    private final PushokSettings pushokSettings;
    private final PushokConnectionRepository pushokRepository;
    private final PushokCredentialGateway pushokCredentials;
    private final ru.growerhub.backend.zigbee.engine.ZigbeeWateringService wateringService;
    private final ru.growerhub.backend.pump.PumpFacade pumpFacade;

    public ZigbeeFacade(
            ZigbeeBridgeSnapshotRepository bridgeRepository,
            ZigbeeDeviceSnapshotRepository deviceRepository,
            ZigbeeCommandResponseSnapshotRepository commandResponseRepository,
            ZigbeeDeviceStateEventRepository stateEventRepository,
            ZigbeeDevicePropertyReadingRepository propertyReadingRepository,
            ZigbeeCoordinatorRepository coordinatorRepository,
            ZigbeeCommandGateway commandGateway,
            ZigbeeBrokerCredentialGateway brokerCredentialGateway,
            ZigbeeSettings zigbeeSettings,
            ZigbeeHistorySettings historySettings,
            ZigbeeSelfServiceSettings selfServiceSettings,
            MqttTopicSettings topicSettings,
            ObjectMapper objectMapper,
            Clock clock,
            @org.springframework.context.annotation.Lazy ru.growerhub.backend.user.UserFacade userFacade,
            EntityManager entityManager,
            ru.growerhub.backend.zigbee.engine.ZigbeeWateringService wateringService,
            @org.springframework.context.annotation.Lazy ru.growerhub.backend.pump.PumpFacade pumpFacade,
            PushokSettings pushokSettings,
            PushokConnectionRepository pushokRepository,
            PushokCredentialGateway pushokCredentials
    ) {
        this.bridgeRepository = bridgeRepository;
        this.deviceRepository = deviceRepository;
        this.commandResponseRepository = commandResponseRepository;
        this.stateEventRepository = stateEventRepository;
        this.propertyReadingRepository = propertyReadingRepository;
        this.coordinatorRepository = coordinatorRepository;
        this.commandGateway = commandGateway;
        this.brokerCredentialGateway = brokerCredentialGateway;
        this.zigbeeSettings = zigbeeSettings;
        this.historySettings = historySettings;
        this.selfServiceSettings = selfServiceSettings;
        this.topicSettings = topicSettings;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.userFacade = userFacade;
        this.entityManager = entityManager;
        this.wateringService = wateringService;
        this.pumpFacade = pumpFacade;
        this.pushokSettings = pushokSettings;
        this.pushokRepository = pushokRepository;
        this.pushokCredentials = pushokCredentials;
    }

    @Transactional(readOnly = true)
    public List<ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Capability> wateringCapabilities(Integer coordinatorId, String ieee) {
        return wateringService.capabilities(coordinatorId, ieee);
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Executor resolveWateringExecutor(
            ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Target target, AuthenticatedUser user, boolean lock) {
        return wateringService.resolve(target, user, lock);
    }

    @Transactional(readOnly = true, noRollbackFor = RuntimeException.class)
    public ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.State wateringState(
            ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Target target, String onValue, String offValue) {
        return wateringService.state(target, onValue, offValue);
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public void startWatering(ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Target target,
            int durationSeconds, AuthenticatedUser user) {
        wateringService.start(target, durationSeconds, user);
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public void stopWatering(ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Target target,
            String offValue, AuthenticatedUser user) {
        wateringService.stop(target, offValue, user);
    }

    @Transactional(readOnly = true)
    public String wateringRoute(Integer id) {
        return coordinatorRepository.findByIdAndArchivedAtIsNull(id).map(ZigbeeCoordinatorEntity::getBaseTopic).orElseThrow();
    }
    @Transactional(readOnly=true)
    public ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.State directWateringState(
            ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Target target,String on,String off) {
        return wateringService.directState(target,on,off);
    }
    @Transactional(readOnly=true)
    public boolean isSimulatedCoordinator(Integer id) { return wateringService.simulated(id); }

    @Transactional(readOnly = true)
    public boolean hasWaterMeter(Integer coordinatorId, Object definition) {
        return ru.growerhub.backend.zigbee.engine.ZigbeeWaterMeter.supports(objectMapper.valueToTree(definition),
                coordinatorRepository.findByIdAndArchivedAtIsNull(coordinatorId).map(ZigbeeCoordinatorEntity::isSimulated).orElse(false));
    }

    @Transactional(readOnly = true)
    public ru.growerhub.backend.zigbee.contract.ZigbeeWaterMeterData.Observation waterMeterState(
            ru.growerhub.backend.zigbee.contract.ZigbeeWateringData.Target target) {
        var coordinator = coordinatorRepository.findByIdAndArchivedAtIsNull(target.coordinatorId()).orElse(null);
        var device = deviceRepository.findByCoordinatorIdAndIeeeAddress(target.coordinatorId(), target.ieeeAddress()).orElse(null);
        if (coordinator == null || device == null || device.getLastLiveStateAt() == null) return null;
        var definition = objectMapper.valueToTree(readJson(device.getBridgeDeviceJson())).path("definition");
        if (!ru.growerhub.backend.zigbee.engine.ZigbeeWaterMeter.supports(definition, coordinator.isSimulated())) return null;
        return ru.growerhub.backend.zigbee.engine.ZigbeeWaterMeter.normalize(definition,
                objectMapper.valueToTree(readJson(device.getLiveStateJson())), device.getLastLiveStateAt());
    }

    @Transactional(readOnly = true)
    public ru.growerhub.backend.zigbee.contract.ZigbeeWaterMeterData.History waterMeterHistory(
            AuthenticatedUser user, UUID coordinatorPublicId, String ieeeAddress,
            LocalDateTime from, LocalDateTime to, int maxEvents) {
        requireSelfService(user);
        var coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        var device = deviceRepository.findByCoordinatorIdAndIeeeAddress(coordinator.getId(), ieeeAddress)
                .filter(value -> !value.isCoordinator())
                .orElseThrow(() -> new DomainException("not_found", "Устройство не найдено"));
        var definition = objectMapper.valueToTree(readJson(device.getBridgeDeviceJson())).path("definition");
        boolean supported = ru.growerhub.backend.zigbee.engine.ZigbeeWaterMeter.supports(definition, coordinator.isSimulated());
        var latest = device.getLastLiveStateAt() == null ? null
                : ru.growerhub.backend.zigbee.engine.ZigbeeWaterMeter.normalize(definition,
                        objectMapper.valueToTree(readJson(device.getLiveStateJson())), device.getLastLiveStateAt());
        if (!supported) return new ru.growerhub.backend.zigbee.contract.ZigbeeWaterMeterData.History(
                false, coordinator.isSimulated(), device.getFriendlyName(), null, List.of(), false);
        var events = stateEventRepository.findByCoordinatorIdAndIeeeAddressAndTsGreaterThanEqualAndTsLessThanEqualOrderByTsAscIdAsc(
                coordinator.getId(), ieeeAddress, from, to, org.springframework.data.domain.PageRequest.of(0, maxEvents + 1));
        var observations = events.stream().limit(maxEvents).map(event ->
                ru.growerhub.backend.zigbee.engine.ZigbeeWaterMeter.normalize(definition,
                        objectMapper.valueToTree(readJson(event.getRawStateJson())), event.getTs())).toList();
        return new ru.growerhub.backend.zigbee.contract.ZigbeeWaterMeterData.History(
                true, coordinator.isSimulated(), device.getFriendlyName(), latest, observations, events.size() > maxEvents);
    }

    @Transactional
    public ru.growerhub.backend.zigbee.contract.ZigbeeSimulationCoordinator createSimulatedCoordinator(
            Integer ownerId, String name) {
        userFacade.requireDemoOwner(ownerId);
        UUID publicId = UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now(clock);
        ZigbeeCoordinatorEntity coordinator = ZigbeeCoordinatorEntity.create(
                publicId, ownerId, name, "sim_" + publicId.toString().replace("-", ""),
                "demo/" + publicId, now);
        coordinator.initializeSimulation();
        coordinator.setStatus(ZigbeeCoordinatorStatus.ONLINE);
        coordinator.setConnectedAt(now);
        coordinator.setLastSeenAt(now);
        coordinatorRepository.saveAndFlush(coordinator);
        return simulationCoordinator(coordinator);
    }

    @Transactional(readOnly = true)
    public ru.growerhub.backend.zigbee.contract.ZigbeeSimulationCoordinator getSimulationCoordinator(Integer ownerId) {
        userFacade.requireDemoOwner(ownerId);
        return coordinatorRepository.findAllByUserIdAndArchivedAtIsNullOrderByCreatedAtAsc(ownerId).stream()
                .filter(ZigbeeCoordinatorEntity::isSimulated).findFirst().map(this::simulationCoordinator)
                .orElseThrow(() -> new DomainException("not_found", "Demo koordinator ne najden"));
    }

    @Transactional(readOnly = true)
    public boolean isSimulatedBaseTopic(String baseTopic) {
        return coordinatorRepository.findByBaseTopicAndArchivedAtIsNull(baseTopic)
                .map(ZigbeeCoordinatorEntity::isSimulated).orElse(false);
    }

    @Transactional(readOnly = true)
    public void requirePhysicalBaseTopic(String baseTopic) {
        ZigbeeCoordinatorEntity coordinator = coordinatorRepository.findByBaseTopicAndArchivedAtIsNull(baseTopic).orElse(null);
        if (coordinator != null && (coordinator.isSimulated() || userFacade.isDemoOwner(coordinator.getUserId()))) {
            throw new DomainException("forbidden", "Demo ne imeet dostupa k MQTT");
        }
    }

    @Transactional(readOnly = true)
    public void requirePhysicalTopic(String topic) {
        for (String base : coordinatorRepository.findSimulatedBaseTopics()) {
            if (topic.equals(base) || topic.startsWith(base + "/")) {
                throw new DomainException("forbidden", "Demo ne imeet dostupa k MQTT");
            }
        }
    }

    @Transactional
    public void recordSimulatedSnapshot(Integer coordinatorId,
            ru.growerhub.backend.zigbee.contract.ZigbeeMqttMessageType type,
            String friendlyName, Object payload, LocalDateTime timestamp) {
        ZigbeeCoordinatorEntity coordinator = coordinatorRepository.findById(coordinatorId)
                .orElseThrow(() -> new DomainException("not_found", "Demo koordinator ne najden"));
        if (!coordinator.isSimulated()) throw new DomainException("forbidden", "Fizicheskij koordinator");
        userFacade.requireDemoOwner(coordinator.getUserId());
        CoordinatorContext context = new CoordinatorContext(coordinator.getId(), coordinator.getBaseTopic(), coordinator);
        ZigbeeMqttSnapshotMessage message = new ZigbeeMqttSnapshotMessage(
                coordinator.getMqttUsername(), coordinator.getBaseTopic(), type,
                coordinator.getBaseTopic() + "/" + friendlyName, friendlyName, friendlyName,
                toJson(payload), payload, timestamp);
        applySnapshot(context, message);
    }

    @Transactional
    public void seedSimulatedHistory(Integer coordinatorId, String friendlyName,
            Map<LocalDateTime, Map<String, Object>> history) {
        ZigbeeCoordinatorEntity coordinator = coordinatorRepository.findById(coordinatorId)
                .orElseThrow(() -> new DomainException("not_found", "Demo koordinator ne najden"));
        if (!coordinator.isSimulated()) throw new DomainException("forbidden", "Fizicheskij koordinator");
        userFacade.requireDemoOwner(coordinator.getUserId());
        ZigbeeDeviceSnapshotEntity device = deviceRepository.findByCoordinatorIdAndFriendlyName(coordinatorId, friendlyName)
                .orElseThrow(() -> new DomainException("not_found", "Demo ustrojstvo ne najdeno"));
        List<ZigbeeDevicePropertyReadingEntity> readings = new ArrayList<>();
        for (var entry : history.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
            Map<String, Object> payload = entry.getValue();
            ZigbeeMqttSnapshotMessage message = new ZigbeeMqttSnapshotMessage(coordinator.getMqttUsername(),
                    coordinator.getBaseTopic(), ru.growerhub.backend.zigbee.contract.ZigbeeMqttMessageType.DEVICE_STATE,
                    coordinator.getBaseTopic() + "/" + friendlyName, friendlyName, friendlyName,
                    toJson(payload), payload, entry.getKey());
            recordDeviceState(device, message, readings,true);
        }
        insertHistoryBatch(readings);
    }

    @Transactional
    public void renameSimulatedDevice(String baseTopic, String from, String to) {
        ZigbeeCoordinatorEntity coordinator = coordinatorRepository.findByBaseTopicAndArchivedAtIsNull(baseTopic)
                .orElseThrow(() -> new DomainException("not_found", "Demo koordinator ne najden"));
        if (!coordinator.isSimulated()) throw new DomainException("forbidden", "Fizicheskij koordinator");
        userFacade.requireDemoOwner(coordinator.getUserId());
        ZigbeeDeviceSnapshotEntity device = deviceRepository.findByCoordinatorIdAndFriendlyName(coordinator.getId(), from)
                .orElseThrow(() -> new DomainException("not_found", "Demo ustrojstvo ne najdeno"));
        device.setFriendlyName(normalizeFriendlyName(to));
        deviceRepository.save(device);
    }

    @Transactional
    public void deleteSimulatedCoordinators(Integer ownerId) {
        userFacade.requireDemoOwner(ownerId);
        for (ZigbeeCoordinatorEntity coordinator : coordinatorRepository.findAllByUserIdAndArchivedAtIsNullOrderByCreatedAtAsc(ownerId)) {
            if (!coordinator.isSimulated()) throw new DomainException("forbidden", "Fizicheskij koordinator");
            Integer id = coordinator.getId();
            propertyReadingRepository.deleteByCoordinatorId(id);
            stateEventRepository.deleteByCoordinatorId(id);
            commandResponseRepository.deleteByCoordinatorId(id);
            deviceRepository.deleteByCoordinatorId(id);
            bridgeRepository.deleteByCoordinatorId(id);
            coordinatorRepository.delete(coordinator);
        }
    }

    private ru.growerhub.backend.zigbee.contract.ZigbeeSimulationCoordinator simulationCoordinator(ZigbeeCoordinatorEntity coordinator) {
        return new ru.growerhub.backend.zigbee.contract.ZigbeeSimulationCoordinator(
                coordinator.getId(), coordinator.getPublicId(), coordinator.getBaseTopic());
    }

    @Transactional
    public ZigbeeCoordinatorCreated createCoordinator(AuthenticatedUser user, String name) {
        requireSelfService(user);
        if (user.isDemo() || userFacade.isDemoOwner(user.id())) throw new DomainException("forbidden", "Demo ne sozdaet MQTT credentials");
        LocalDateTime now = LocalDateTime.now(clock);
        enforceCredentialCooldown(user.id(), now);
        String normalizedName = normalizeCoordinatorName(name);
        String mqttUsername = generateMqttUsername();
        String password = generatePassword();
        String clientId = mqttUsername;
        String baseTopic = topicSettings.getZigbeeUserPrefix() + "/" + mqttUsername;

        brokerCredentialGateway.provision(
                mqttUsername,
                password,
                clientId,
                selfServiceSettings.getBrokerRole()
        );
        try {
            ZigbeeCoordinatorEntity coordinator = ZigbeeCoordinatorEntity.create(
                    UUID.randomUUID(),
                    user.id(),
                    normalizedName,
                    mqttUsername,
                    baseTopic,
                    now
            );
            coordinatorRepository.saveAndFlush(coordinator);
            return new ZigbeeCoordinatorCreated(
                    toCoordinatorSummary(coordinator),
                    buildSetup(coordinator, password)
            );
        } catch (RuntimeException ex) {
            try {
                brokerCredentialGateway.revoke(mqttUsername, selfServiceSettings.getBrokerRole());
            } catch (RuntimeException ignored) {
                // Otkat broker client vypolnjaetsja po vozmozhnosti bez raskrytija credentials.
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public List<ZigbeeCoordinatorSummary> listCoordinators(AuthenticatedUser user) {
        requireSelfService(user);
        return coordinatorRepository.findAllByUserIdAndArchivedAtIsNullOrderByCreatedAtAsc(user.id()).stream()
                .map(this::toCoordinatorSummary)
                .toList();
    }

    public boolean isPushokAvailable(AuthenticatedUser user) {
        return user != null && !user.isDemo() && selfServiceSettings.isEnabled() && pushokSettings.isEnabled();
    }

    @Transactional
    public ZigbeeCoordinatorSummary createPushokCoordinator(AuthenticatedUser user, String name, String hubId) {
        requireSelfService(user);
        if (!isPushokAvailable(user) || userFacade.isDemoOwner(user.id()))
            throw new DomainException("forbidden", "Подключение ПушОк сейчас недоступно");
        String normalizedHub = hubId == null ? "" : hubId.strip();
        if (!normalizedHub.matches(pushokSettings.getHubIdPattern()))
            throw new DomainException("bad_request", "Введите ID шлюза вида pushok-A1B2C3-1234 из Управлятора");
        var existing = pushokRepository.findByHubId(normalizedHub);
        if (existing.isPresent()) {
            var owner = coordinatorRepository.findByIdAndArchivedAtIsNull(existing.get().getCoordinatorId()).orElseThrow();
            if (owner.getUserId().equals(user.id())) return toCoordinatorSummary(owner);
            var previous = existing.get();
            var now = LocalDateTime.now(clock);
            if (previous.getHubPublicKey() != null || (!"ERROR".equals(previous.getStatus())
                    && previous.getAttemptAt().plusSeconds(pushokSettings.getPairingReservationSeconds()).isAfter(now)))
                throw new DomainException("conflict", "Этот шлюз уже подключён или проходит привязку в GrowerHub");
            // Nepodtverzhdennyj ID ne dolzhen navsegda blokirovat nastoyashchego vladelca.
            brokerCredentialGateway.revoke(owner.getMqttUsername(), selfServiceSettings.getBrokerRole());
            owner.setArchivedAt(now);
            owner.setStatus(ZigbeeCoordinatorStatus.ARCHIVED);
            pushokRepository.delete(previous);
            pushokRepository.flush();
        }
        long count = coordinatorRepository.findAllByUserIdAndArchivedAtIsNullOrderByCreatedAtAsc(user.id()).stream()
                .filter(ZigbeeCoordinatorEntity::isPushok).count();
        if (count >= pushokSettings.getMaxConnectionsPerUser())
            throw new DomainException("conflict", "Достигнут лимит подключений ПушОк");
        var created = createCoordinator(user, name);
        try {
            var coordinator = findOwnedCoordinator(user, created.coordinator().id());
            coordinator.initializePushok();
            String encrypted = pushokCredentials.createEncryptedCredentials(coordinator.getPublicId(), created.setup().password());
            pushokRepository.saveAndFlush(new PushokConnectionEntity(coordinator.getId(), normalizedHub, encrypted, LocalDateTime.now(clock)));
            return toCoordinatorSummary(coordinator);
        } catch (RuntimeException error) {
            try { brokerCredentialGateway.revoke(created.coordinator().mqttUsername(), selfServiceSettings.getBrokerRole()); }
            catch (RuntimeException ignored) { /* Otkat ne raskryvaet credentials. */ }
            throw error;
        }
    }

    @Transactional
    public ZigbeeCoordinatorSummary retryPushokPairing(AuthenticatedUser user, UUID publicId) {
        requireSelfService(user);
        if (!isPushokAvailable(user)) throw new DomainException("forbidden", "Подключение ПушОк сейчас недоступно");
        var coordinator = findOwnedCoordinator(user, publicId);
        var connection = pushokRepository.findById(coordinator.getId())
                .orElseThrow(() -> new DomainException("not_found", "Подключение не найдено"));
        LocalDateTime now = LocalDateTime.now(clock);
        if (connection.getAttemptAt().plusSeconds(selfServiceSettings.getCredentialCooldownSeconds()).isAfter(now))
            throw new DomainException("too_many_requests", "Подождите немного перед повторным подключением");
        connection.requestPairing(now);
        coordinator.setStatus(ZigbeeCoordinatorStatus.PROVISIONING);
        return toCoordinatorSummary(coordinator);
    }

    @Transactional(readOnly = true)
    public List<PushokConnection> getPushokConnections() {
        if (!pushokSettings.isEnabled()) return List.of();
        List<PushokConnection> result = new ArrayList<>();
        for (var connection : pushokRepository.findAll()) {
            if (!Set.of("PAIRING", "ACTIVE").contains(connection.getStatus())) continue;
            var coordinator = coordinatorRepository.findByIdAndArchivedAtIsNull(connection.getCoordinatorId()).orElse(null);
            if (coordinator == null || coordinator.isSimulated() || !coordinator.isPushok()) continue;
            result.add(new PushokConnection(coordinator.getId(), coordinator.getPublicId(), connection.getHubId(),
                    coordinator.getMqttUsername(), coordinator.getBaseTopic(), selfServiceSettings.getMqttServer(),
                    connection.getEncryptedCredentials(), connection.getHubPublicKey(), connection.getStatus(), connection.getAttemptAt()));
        }
        return List.copyOf(result);
    }

    @Transactional
    public boolean reportPushokPairing(Integer coordinatorId, LocalDateTime attemptAt, String publicKey, String errorCode) {
        var coordinator = coordinatorRepository.findByIdAndArchivedAtIsNull(coordinatorId).orElse(null);
        var connection = pushokRepository.findById(coordinatorId).orElse(null);
        if (coordinator == null || coordinator.isSimulated() || !coordinator.isPushok() || connection == null
                || !Objects.equals(connection.getAttemptAt(), attemptAt)) return false;
        LocalDateTime now = LocalDateTime.now(clock);
        if (errorCode == null) connection.paired(publicKey);
        else {
            String safeCode = Set.of("PAIRING_REQUIRED", "CLOUD_UNAVAILABLE", "HUB_IDENTITY_CHANGED", "HUB_PROTOCOL_ERROR", "HUB_COMMAND_REJECTED")
                    .contains(errorCode) ? errorCode : "CLOUD_UNAVAILABLE";
            connection.fail(safeCode);
            coordinator.setStatus("ACTIVE".equals(connection.getStatus())
                    ? ZigbeeCoordinatorStatus.OFFLINE : ZigbeeCoordinatorStatus.ERROR);
            bridgeRepository.findById(coordinatorId).ifPresent(bridge -> {
                bridge.setState("offline");
                bridge.setUpdatedAt(now);
            });
        }
        coordinator.setUpdatedAt(now);
        return true;
    }

    @Transactional(readOnly = true)
    public ZigbeeProductAnalytics getProductAnalytics() {
        List<ZigbeeCoordinatorEntity> all = coordinatorRepository.findAll().stream().filter(c -> !c.isSimulated()).toList();
        LocalDateTime now = LocalDateTime.now(clock);
        Set<Integer> usersWithCoordinator = new HashSet<>();
        Set<Integer> usersWithConnectedCoordinator = new HashSet<>();
        Set<Integer> usersWithFirstDevice = new HashSet<>();
        long connected = 0;
        long active1d = 0;
        long active7d = 0;
        long active28d = 0;

        for (ZigbeeCoordinatorEntity coordinator : all) {
            usersWithCoordinator.add(coordinator.getUserId());
            if (coordinator.getConnectedAt() != null) {
                connected++;
                usersWithConnectedCoordinator.add(coordinator.getUserId());
            }
            if (coordinator.getFirstDeviceSeenAt() != null) {
                usersWithFirstDevice.add(coordinator.getUserId());
            }
            if (coordinator.getArchivedAt() != null || coordinator.getLastSeenAt() == null) {
                continue;
            }
            if (!coordinator.getLastSeenAt().isBefore(now.minusDays(1))) {
                active1d++;
            }
            if (!coordinator.getLastSeenAt().isBefore(now.minusDays(7))) {
                active7d++;
            }
            if (!coordinator.getLastSeenAt().isBefore(now.minusDays(28))) {
                active28d++;
            }
        }

        return new ZigbeeProductAnalytics(
                usersWithCoordinator,
                usersWithConnectedCoordinator,
                usersWithFirstDevice,
                all.size(),
                connected,
                active1d,
                active7d,
                active28d
        );
    }

    @Transactional(readOnly = true)
    public ZigbeeCoordinatorSummary getCoordinator(AuthenticatedUser user, UUID coordinatorPublicId) {
        requireSelfService(user);
        return toCoordinatorSummary(findOwnedCoordinator(user, coordinatorPublicId));
    }
    @Transactional(readOnly=true)
    public boolean confirmedLiveCoordinator(AuthenticatedUser user,UUID publicId,LocalDateTime since) {
        var summary=getCoordinator(user,publicId);
        return "ONLINE".equals(String.valueOf(summary.status())) && summary.lastSeenAt()!=null && summary.lastSeenAt().isAfter(since);
    }

    @Transactional(readOnly=true)
    public boolean confirmedRecoveryConnection(AuthenticatedUser user,UUID publicId,java.time.LocalDateTime requested) {
        var summary=getCoordinator(user,publicId);
        var row=coordinatorRepository.findByPublicIdAndUserIdAndArchivedAtIsNull(publicId,user.id()).orElseThrow();
        return row.getCredentialIssuedAt()!=null && row.getCredentialIssuedAt().isAfter(requested) &&
                summary.lastSeenAt()!=null && summary.lastSeenAt().isAfter(row.getCredentialIssuedAt()) &&
                "ONLINE".equals(String.valueOf(summary.status()));
    }

    @Transactional(readOnly = true)
    public List<ZigbeeOwnedDeviceData> getDevicesForUser(AuthenticatedUser user) {
        if (user == null || user.id() == null) {
            throw new DomainException("unauthorized", "Необходимо войти в аккаунт");
        }
        if (!selfServiceSettings.isEnabled() && !user.isDemo() && !user.isAdmin()) {
            return List.of();
        }
        List<ZigbeeCoordinatorEntity> coordinators = coordinatorRepository
                .findAllByUserIdAndArchivedAtIsNullOrderByCreatedAtAsc(user.id());
        return collectCoordinatorDevices(coordinators);
    }

    @Transactional(readOnly = true)
    public List<ZigbeeOwnedDeviceData> getDevicesForAutomation() {
        List<ZigbeeCoordinatorEntity> coordinators = coordinatorRepository
                .findAllByArchivedAtIsNullOrderByCreatedAtAsc().stream().filter(coordinator -> !coordinator.isSimulated()).toList();
        List<ZigbeeOwnedDeviceData> result = new ArrayList<>(collectCoordinatorDevices(coordinators));
        boolean hasLegacy = coordinators.stream().anyMatch(item -> item.getId().equals(LEGACY_COORDINATOR_ID));
        if (!hasLegacy) {
            for (ZigbeeDeviceSnapshotEntity device : deviceRepository
                    .findAllByCoordinatorIdOrderByCoordinatorDescFriendlyNameAsc(LEGACY_COORDINATOR_ID)) {
                result.add(new ZigbeeOwnedDeviceData(
                        LEGACY_COORDINATOR_ID,
                        LEGACY_COORDINATOR_PUBLIC_ID,
                        "Legacy coordinator",
                        toDeviceData(device)
                ));
            }
        }
        return List.copyOf(result);
    }

    @Transactional
    public ZigbeeCoordinatorSetup rotateCoordinatorCredentials(
            AuthenticatedUser user,
            UUID coordinatorPublicId
    ) {
        requireSelfService(user);
        ZigbeeCoordinatorEntity coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        requireWateringIdle(coordinator);
        if (coordinator.isPushok()) throw new DomainException("bad_request", "Доступ ПушОк обновляется через повторное сопряжение");
        LocalDateTime now = LocalDateTime.now(clock);
        requirePhysicalBaseTopic(coordinator.getBaseTopic());
        enforceCoordinatorCredentialCooldown(coordinator, now);
        String password = generatePassword();
        brokerCredentialGateway.rotate(coordinator.getMqttUsername(), password);
        coordinator.setCredentialIssuedAt(now);
        coordinator.setStatus(ZigbeeCoordinatorStatus.OFFLINE);
        coordinator.setUpdatedAt(now);
        coordinatorRepository.save(coordinator);
        return buildSetup(coordinator, password);
    }

    @Transactional
    public void archiveCoordinator(AuthenticatedUser user, UUID coordinatorPublicId) {
        requireSelfService(user);
        ZigbeeCoordinatorEntity coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        requireWateringIdle(coordinator);
        requirePhysicalBaseTopic(coordinator.getBaseTopic());
        brokerCredentialGateway.revoke(coordinator.getMqttUsername(), selfServiceSettings.getBrokerRole());
        if (coordinator.isPushok()) pushokRepository.deleteById(coordinator.getId());
        LocalDateTime now = LocalDateTime.now(clock);
        coordinator.setArchivedAt(now);
        coordinator.setStatus(ZigbeeCoordinatorStatus.ARCHIVED);
        coordinator.setUpdatedAt(now);
        coordinatorRepository.save(coordinator);
    }

    private void requireWateringIdle(ZigbeeCoordinatorEntity coordinator) {
        coordinatorRepository.lockActiveById(coordinator.getId())
                .orElseThrow(() -> new DomainException("not_found", "Координатор не найден"));
        if (pumpFacade.hasActiveZigbeeSession(coordinator.getId())) {
            throw new DomainException("conflict", "Сначала остановите полив и дождитесь подтверждения закрытия клапана");
        }
    }

    @Transactional(readOnly = true)
    public ZigbeeOverviewData getOverview(AuthenticatedUser user, UUID coordinatorPublicId) {
        requireSelfService(user);
        ZigbeeCoordinatorEntity coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        return getOverview(coordinator.getId(), coordinator.getBaseTopic());
    }

    @Transactional(readOnly = true)
    public List<ZigbeeHistoryPoint> getHistory(
            AuthenticatedUser user,
            UUID coordinatorPublicId,
            String ieeeAddress,
            String property,
            Integer hours
    ) {
        requireSelfService(user);
        ZigbeeCoordinatorEntity coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        return getHistory(coordinator.getId(), ieeeAddress, property, hours);
    }

    @Transactional
    public ZigbeeCommandPublishResult permitJoin(
            AuthenticatedUser user,
            UUID coordinatorPublicId,
            Integer seconds
    ) {
        requireSelfService(user);
        ZigbeeCoordinatorEntity coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        if (coordinator.isPushok()) throw new DomainException("bad_request", "Добавляйте устройства в Управляторе — GrowerHub получит их автоматически");
        return permitJoin(coordinator.getBaseTopic(), seconds);
    }

    @Transactional
    public ZigbeeCommandPublishResult setDeviceProperty(
            AuthenticatedUser user,
            UUID coordinatorPublicId,
            String ieeeAddress,
            String property,
            Object value
    ) {
        requireSelfService(user);
        ZigbeeCoordinatorEntity coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        String normalizedProperty = normalizeProperty(property);
        if (!selfServiceSettings.getWritableProperties().contains(normalizedProperty)) {
            throw new DomainException("bad_request", "Свойство Zigbee недоступно для безопасного управления");
        }
        return setDeviceProperty(
                coordinator.getId(),
                coordinator.getBaseTopic(),
                ieeeAddress,
                normalizedProperty,
                value
        );
    }

    @Transactional(readOnly = true)
    public void validateHomeProperty(AuthenticatedUser owner, UUID id, String ieee, String property, Object value) {
        requireSelfService(owner);
        var coordinator=findOwnedCoordinator(owner,id);
        String p=normalizeProperty(property);
        if (!selfServiceSettings.getWritableProperties().contains(p))
            throw new DomainException("bad_request","Свойство Zigbee недоступно для безопасного управления");
        normalizedCommand(coordinator.getId(),findControllableDevice(coordinator.getId(),ieee),p,value);
    }

    @Transactional(readOnly = true)
    public ru.growerhub.backend.zigbee.contract.ZigbeeControlObservation controlObservation(
            AuthenticatedUser user, UUID coordinatorPublicId, String ieeeAddress, String property) {
        var coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        var device = deviceRepository.findByCoordinatorIdAndIeeeAddress(coordinator.getId(), ieeeAddress)
                .orElseThrow(() -> new DomainException("not_found", "Устройство не найдено"));
        var properties = objectMapper.valueToTree(readJson(device.getLivePropertiesJson()));
        var entry = properties.path(property);
        Object value = null;
        LocalDateTime at = null;
        if (entry.hasNonNull("at") && entry.has("value")) {
            try {
                at = LocalDateTime.parse(entry.get("at").asText());
                value = objectMapper.convertValue(entry.get("value"), Object.class);
            } catch (RuntimeException ignored) { /* Nekorrektnoe nablyudenie ne podtverzhdaet komandu. */ }
        } else if (device.getLivePropertiesJson() == null) {
            var raw = objectMapper.valueToTree(readJson(device.getLiveStateJson()));
            if (raw.has(property)) { value = objectMapper.convertValue(raw.get(property), Object.class); at = device.getLastLiveStateAt(); }
        }
        return new ru.growerhub.backend.zigbee.contract.ZigbeeControlObservation(value, at,
                !Boolean.TRUE.equals(device.getDisabled()) && !"offline".equalsIgnoreCase(device.getAvailability()));
    }

    @Transactional
    public ZigbeeCommandPublishResult setOwnedAdminDeviceProperty(AuthenticatedUser user, UUID coordinatorPublicId,
            String ieeeAddress, String property, Object value) {
        if (user == null || !user.isAdmin()) throw new DomainException("forbidden", "Нужны права администратора");
        var coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        return setDeviceProperty(coordinator.getId(), coordinator.getBaseTopic(), ieeeAddress, property, value);
    }

    @Transactional
    public ZigbeeCommandPublishResult setDeviceState(
            AuthenticatedUser user,
            UUID coordinatorPublicId,
            String ieeeAddress,
            String state
    ) {
        return setDeviceProperty(user, coordinatorPublicId, ieeeAddress, "state", normalizeState(state));
    }

    @Transactional
    public ZigbeeCommandPublishResult renameDevice(
            AuthenticatedUser user,
            UUID coordinatorPublicId,
            String ieeeAddress,
            String friendlyName
    ) {
        requireSelfService(user);
        ZigbeeCoordinatorEntity coordinator = findOwnedCoordinator(user, coordinatorPublicId);
        if (coordinator.isPushok()) throw new DomainException("bad_request", "Переименуйте устройство в Управляторе — имя обновится автоматически");
        return renameDevice(coordinator.getId(), coordinator.getBaseTopic(), ieeeAddress, friendlyName);
    }

    @Transactional
    public ZigbeeCommandPublishResult setAutomationDeviceProperty(
            Integer coordinatorId,
            String ieeeAddress,
            String property,
            Object value
    ) {
        ZigbeeCoordinatorEntity coordinator = coordinatorRepository
                .findByIdAndArchivedAtIsNull(coordinatorId)
                .orElseThrow(() -> new DomainException("not_found", "Координатор не найден"));
        String normalizedProperty = normalizeProperty(property);
        if (!selfServiceSettings.getWritableProperties().contains(normalizedProperty)) {
            throw new DomainException("bad_request", "Свойство Zigbee недоступно для безопасного управления");
        }
        return setDeviceProperty(
                coordinator.getId(),
                coordinator.getBaseTopic(),
                ieeeAddress,
                normalizedProperty,
                value
        );
    }

    @Transactional(readOnly = true)
    public ZigbeeOverviewData getOverview() {
        return getOverview(LEGACY_COORDINATOR_ID, topicSettings.getZigbeeBase());
    }

    private ZigbeeOverviewData getOverview(Integer coordinatorId, String baseTopic) {
        ZigbeeBridgeSnapshotEntity bridge = bridgeRepository.findById(coordinatorId).orElse(null);
        ZigbeeBridgeData bridgeData = bridge != null
                ? new ZigbeeBridgeData(
                        bridge.getBaseTopic(),
                        bridge.getState(),
                        readJson(bridge.getInfoJson()),
                        bridge.getPermitJoin(),
                        bridge.getPermitJoinEnd(),
                        bridge.getVersion(),
                        bridge.getUpdatedAt())
                : new ZigbeeBridgeData(baseTopic, null, null, null, null, null, null);

        ZigbeeCoordinatorData coordinator = buildCoordinator(coordinatorId, bridge);
        List<ZigbeeDeviceData> devices = deviceRepository
                .findAllByCoordinatorIdOrderByCoordinatorDescFriendlyNameAsc(coordinatorId).stream()
                .map(this::toDeviceData)
                .toList();
        ZigbeeCommandResponseData response = commandResponseRepository
                .findById(coordinatorId)
                .map(this::toCommandResponseData)
                .orElse(null);
        return new ZigbeeOverviewData(bridgeData, coordinator, devices, response);
    }

    @Transactional(readOnly = true)
    public List<ZigbeeHistoryPoint> getHistory(String ieeeAddress, String property, Integer hours) {
        return getHistory(LEGACY_COORDINATOR_ID, ieeeAddress, property, hours);
    }

    @Transactional(readOnly = true)
    public List<ZigbeeHistoryPoint> getHistoryForAdmin(
            UUID coordinatorPublicId,
            String ieeeAddress,
            String property,
            Integer hours
    ) {
        if (coordinatorPublicId == null) {
            throw new DomainException("not_found", "Koordinator ne najden");
        }
        ZigbeeCoordinatorEntity coordinator = coordinatorRepository
                .findByPublicIdAndArchivedAtIsNull(coordinatorPublicId)
                .orElseThrow(() -> new DomainException("not_found", "Koordinator ne najden"));
        return getHistory(coordinator.getId(), ieeeAddress, property, hours);
    }

    private List<ZigbeeHistoryPoint> getHistory(
            Integer coordinatorId,
            String ieeeAddress,
            String property,
            Integer hours
    ) {
        if (ieeeAddress == null || ieeeAddress.isBlank()) {
            throw new DomainException("bad_request", "Поле ieee_address обязательно");
        }
        String normalizedProperty = normalizeProperty(property);
        ZigbeeDeviceSnapshotEntity device = deviceRepository
                .findByCoordinatorIdAndIeeeAddress(coordinatorId, ieeeAddress)
                .orElse(null);
        if (device == null) {
            throw new DomainException("not_found", "Устройство Zigbee не найдено");
        }
        int resolvedHours = hours != null ? hours : historySettings.getDefaultHours();
        LocalDateTime since = utcDateTime(clock.instant()).minusHours(resolvedHours);
        int maxPoints = Math.max(1, historySettings.getMaxPoints());
        int maxDiscretePoints = Math.max(maxPoints, historySettings.getMaxDiscretePoints());
        ZigbeeDevicePropertyReadingEntity latest = propertyReadingRepository.findLatestHistoryPoint(
                coordinatorId,
                device.getIeeeAddress(),
                normalizedProperty,
                since
        );
        if (latest == null) {
            return List.of();
        }
        String canonicalProperty = canonicalHistoryProperty(normalizedProperty);
        List<ZigbeeDevicePropertyReadingEntity> rows;
        if (historySettings.getEventProperties().contains(canonicalProperty)) {
            rows = propertyReadingRepository.findLatestEventHistory(
                    coordinatorId,
                    device.getIeeeAddress(),
                    normalizedProperty,
                    since,
                    maxPoints
            );
        } else if (latest.getValueNumeric() != null) {
            rows = propertyReadingRepository.findBucketedNumericHistory(
                    coordinatorId,
                    device.getIeeeAddress(),
                    normalizedProperty,
                    since,
                    maxPoints
            );
        } else {
            rows = downsampleTransitions(
                    propertyReadingRepository.findDiscreteTransitions(
                            coordinatorId,
                            device.getIeeeAddress(),
                            normalizedProperty,
                            since
                    ),
                    maxDiscretePoints
            );
        }
        List<ZigbeeHistoryPoint> payload = new ArrayList<>();
        for (ZigbeeDevicePropertyReadingEntity row : rows) {
            payload.add(new ZigbeeHistoryPoint(
                    row.getTs(),
                    row.getProperty(),
                    normalizedHistoryValue(row),
                    rawHistoryValue(row),
                    row.getValueText(),
                    row.getValueBoolean()
            ));
        }
        return payload;
    }

    @Transactional(readOnly = true)
    public ZigbeePowerStatistics getPowerStatisticsForAutomation(
            Integer coordinatorId,
            String ieeeAddress,
            String stateProperty,
            String onValue,
            Integer hours,
            String timezone
    ) {
        if (coordinatorId == null || ieeeAddress == null || ieeeAddress.isBlank()) {
            throw new DomainException("not_found", "Устройство Zigbee не найдено");
        }
        int resolvedHours = hours != null ? hours : historySettings.getDefaultHours();
        if (!POWER_STATISTICS_HOURS.contains(resolvedHours)) {
            throw new DomainException("bad_request", "Параметр hours должен быть одним из: 1, 24, 168, 720");
        }
        ZoneId zone;
        try {
            zone = ZoneId.of(timezone);
        } catch (RuntimeException error) {
            throw new DomainException("bad_request", "Некорректный часовой пояс");
        }
        ZigbeeDeviceSnapshotEntity device = deviceRepository
                .findByCoordinatorIdAndIeeeAddress(coordinatorId, ieeeAddress)
                .orElseThrow(() -> new DomainException("not_found", "Устройство Zigbee не найдено"));
        String normalizedStateProperty = normalizeProperty(stateProperty);
        String normalizedOnValue = onValue == null || onValue.isBlank() ? "ON" : onValue.trim();
        UnitConversion powerConversion = propertyConversion(device, "power", UnitKind.POWER);
        UnitConversion energyConversion = propertyConversion(device, "energy", UnitKind.ENERGY);
        boolean powerSupported = powerConversion != null && propertyIsAvailable(device, "power");
        boolean energySupported = energyConversion != null && propertyIsAvailable(device, "energy");

        List<ZigbeeHistoryPoint> chartPoints;
        String chartKind;
        String chartUnit;
        if (powerSupported) {
            chartKind = "power";
            chartUnit = "W";
            chartPoints = getHistory(coordinatorId, ieeeAddress, "power", resolvedHours).stream()
                    .map(point -> convertHistoryPoint(point, powerConversion.factor(), "power"))
                    .toList();
        } else {
            chartKind = "binary";
            chartUnit = null;
            chartPoints = getHistory(coordinatorId, ieeeAddress, normalizedStateProperty, resolvedHours);
        }

        Instant now = clock.instant();
        int dayCount = Math.max(1, historySettings.getDailySummaryDays());
        LocalDate today = now.atZone(zone).toLocalDate();
        LocalDate firstDay = today.minusDays(dayCount - 1L);
        LocalDateTime windowStart = utcDateTime(firstDay.atStartOfDay(zone).toInstant());
        LocalDateTime windowEnd = utcDateTime(now);
        List<ZigbeeDevicePropertyReadingEntity> stateReadings = historyWithBaseline(
                coordinatorId,
                device.getIeeeAddress(),
                normalizedStateProperty,
                windowStart,
                windowEnd
        );
        List<ZigbeeDevicePropertyReadingEntity> energyReadings = energySupported
                ? historyWithBaseline(
                        coordinatorId,
                        device.getIeeeAddress(),
                        "energy",
                        windowStart,
                        windowEnd
                )
                : List.of();
        List<ZigbeePowerStatistics.DailyUsage> daily = new ArrayList<>();
        for (int offset = 0; offset < dayCount; offset++) {
            LocalDate date = firstDay.plusDays(offset);
            Instant dayStart = date.atStartOfDay(zone).toInstant();
            Instant nextDayStart = date.plusDays(1).atStartOfDay(zone).toInstant();
            Instant dayEnd = nextDayStart.isAfter(now) ? now : nextDayStart;
            daily.add(new ZigbeePowerStatistics.DailyUsage(
                    date,
                    calculateOnDurationSeconds(
                            stateReadings,
                            dayStart,
                            dayEnd,
                            normalizedOnValue
                    ),
                    energySupported
                            ? calculateEnergyKwh(
                                    energyReadings,
                                    dayStart,
                                    dayEnd,
                                    energyConversion.factor()
                            )
                            : null,
                    date.equals(today)
            ));
        }
        return new ZigbeePowerStatistics(
                chartKind,
                chartUnit,
                chartPoints,
                energySupported,
                daily.stream().sorted((left, right) -> right.date().compareTo(left.date())).toList()
        );
    }

    private List<ZigbeeDevicePropertyReadingEntity> historyWithBaseline(
            Integer coordinatorId,
            String ieeeAddress,
            String property,
            LocalDateTime fromTs,
            LocalDateTime toTs
    ) {
        List<ZigbeeDevicePropertyReadingEntity> result = new ArrayList<>();
        ZigbeeDevicePropertyReadingEntity baseline = propertyReadingRepository
                .findFirstByCoordinatorIdAndIeeeAddressAndPropertyAndTsLessThanEqualOrderByTsDescIdDesc(
                        coordinatorId,
                        ieeeAddress,
                        property,
                        fromTs
                );
        if (baseline != null) {
            result.add(baseline);
        }
        result.addAll(propertyReadingRepository.findHistoryAfterUntil(
                coordinatorId,
                ieeeAddress,
                property,
                fromTs,
                toTs
        ));
        return result;
    }

    private Long calculateOnDurationSeconds(
            List<ZigbeeDevicePropertyReadingEntity> readings,
            Instant dayStart,
            Instant dayEnd,
            String onValue
    ) {
        ZigbeeDevicePropertyReadingEntity baseline = latestAtOrBefore(readings, dayStart);
        if (baseline == null) {
            return null;
        }
        boolean on = historyValueIsOn(baseline, onValue);
        Instant cursor = dayStart;
        long seconds = 0;
        for (ZigbeeDevicePropertyReadingEntity reading : readings) {
            Instant timestamp = readingInstant(reading);
            if (!timestamp.isAfter(dayStart) || timestamp.isAfter(dayEnd)) {
                continue;
            }
            if (on) {
                seconds += Duration.between(cursor, timestamp).getSeconds();
            }
            cursor = timestamp;
            on = historyValueIsOn(reading, onValue);
        }
        if (on && cursor.isBefore(dayEnd)) {
            seconds += Duration.between(cursor, dayEnd).getSeconds();
        }
        return Math.max(0L, seconds);
    }

    private Double calculateEnergyKwh(
            List<ZigbeeDevicePropertyReadingEntity> readings,
            Instant dayStart,
            Instant dayEnd,
            double factor
    ) {
        ZigbeeDevicePropertyReadingEntity baseline = latestAtOrBefore(readings, dayStart);
        if (baseline == null || baseline.getValueNumeric() == null) {
            return null;
        }
        double previous = baseline.getValueNumeric();
        double consumed = 0.0;
        boolean hasReading = false;
        for (ZigbeeDevicePropertyReadingEntity reading : readings) {
            Instant timestamp = readingInstant(reading);
            if (!timestamp.isAfter(dayStart) || timestamp.isAfter(dayEnd) || reading.getValueNumeric() == null) {
                continue;
            }
            double current = reading.getValueNumeric();
            double delta = current - previous;
            if (delta > 0.0) {
                consumed += delta;
            }
            previous = current;
            hasReading = true;
        }
        return hasReading ? consumed * factor : null;
    }

    private ZigbeeDevicePropertyReadingEntity latestAtOrBefore(
            List<ZigbeeDevicePropertyReadingEntity> readings,
            Instant boundary
    ) {
        ZigbeeDevicePropertyReadingEntity latest = null;
        for (ZigbeeDevicePropertyReadingEntity reading : readings) {
            if (readingInstant(reading).isAfter(boundary)) {
                break;
            }
            latest = reading;
        }
        return latest;
    }

    private boolean historyValueIsOn(ZigbeeDevicePropertyReadingEntity reading, String onValue) {
        if (reading.getValueText() != null && onValue.equalsIgnoreCase(reading.getValueText().trim())) {
            return true;
        }
        Double value = normalizedHistoryValue(reading);
        return value != null && value >= 0.5;
    }

    private UnitConversion propertyConversion(
            ZigbeeDeviceSnapshotEntity device,
            String property,
            UnitKind kind
    ) {
        ZigbeeFeatureData feature = toDeviceData(device).metrics().stream()
                .filter(item -> property.equalsIgnoreCase(item.property()))
                .findFirst()
                .orElse(null);
        String unit = feature != null ? feature.unit() : null;
        if (unit == null || unit.isBlank()) {
            return new UnitConversion(kind == UnitKind.POWER ? "W" : "kWh", 1.0);
        }
        String normalized = unit.trim().toLowerCase(Locale.ROOT);
        if (kind == UnitKind.POWER) {
            return switch (normalized) {
                case "w" -> new UnitConversion("W", 1.0);
                case "kw" -> new UnitConversion("W", 1000.0);
                case "mw" -> new UnitConversion("W", 0.001);
                default -> null;
            };
        }
        return switch (normalized) {
            case "kwh" -> new UnitConversion("kWh", 1.0);
            case "wh" -> new UnitConversion("kWh", 0.001);
            default -> null;
        };
    }

    private boolean propertyIsAvailable(ZigbeeDeviceSnapshotEntity device, String property) {
        ZigbeeDeviceData data = toDeviceData(device);
        boolean exposed = data.metrics().stream()
                .anyMatch(feature -> property.equalsIgnoreCase(feature.property()));
        if (exposed) {
            return true;
        }
        Object state = data.state();
        return state instanceof Map<?, ?> map && map.get(property) instanceof Number;
    }

    private ZigbeeHistoryPoint convertHistoryPoint(
            ZigbeeHistoryPoint point,
            double factor,
            String property
    ) {
        return new ZigbeeHistoryPoint(
                point.ts(),
                property,
                point.value() != null ? point.value() * factor : null,
                point.rawValue(),
                point.valueText(),
                point.valueBoolean()
        );
    }

    private Instant readingInstant(ZigbeeDevicePropertyReadingEntity reading) {
        return reading.getTs().toInstant(ZoneOffset.UTC);
    }

    private LocalDateTime utcDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    @Transactional(readOnly = true)
    public LocalDateTime getOldestHistoryTimestamp() {
        LocalDateTime eventTs = stateEventRepository.findOldestTimestamp();
        LocalDateTime propertyTs = propertyReadingRepository.findOldestTimestamp();
        if (eventTs == null) {
            return propertyTs;
        }
        if (propertyTs == null) {
            return eventTs;
        }
        return eventTs.isBefore(propertyTs) ? eventTs : propertyTs;
    }

    @Transactional
    public int compactHistoryDay(LocalDateTime fromTs, LocalDateTime toTs) {
        int deleted = 0;
        if (!historySettings.getIgnoredProperties().isEmpty()) {
            deleted += propertyReadingRepository.deleteIgnoredDay(
                    fromTs,
                    toTs,
                    historySettings.getIgnoredProperties()
            );
        }
        deleted += propertyReadingRepository.compactNumericDay(fromTs, toTs);
        Set<String> eventProperties = historySettings.getEventProperties().isEmpty()
                ? Set.of("__growerhub_no_event_property__")
                : historySettings.getEventProperties();
        deleted += propertyReadingRepository.compactDiscreteDay(fromTs, toTs, eventProperties);
        deleted += stateEventRepository.deleteOrphanedDay(fromTs, toTs);
        return deleted;
    }

    @Transactional
    public void handleMqttSnapshot(ZigbeeMqttSnapshotMessage message) {
        if (message == null || message.type() == null) {
            return;
        }
        CoordinatorContext context = resolveInboundCoordinator(message);
        if (context == null) {
            return;
        }
        if (context.coordinator() != null && context.coordinator().isSimulated()) return;
        if (message.type() == ZigbeeMqttMessageType.BRIDGE_DEVICES && !(message.payload() instanceof List<?>)) return;
        if (message.type() == ZigbeeMqttMessageType.DEVICE_TOPIC) {
            message = resolveDeviceTopic(context, message);
            if (message == null) return;
        }
        applySnapshot(context, message);
    }

    private ZigbeeMqttSnapshotMessage resolveDeviceTopic(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        String relativeTopic = message.relativeTopic();
        Object inventory = bridgeRepository.findById(context.coordinatorId())
                .map(bridge -> readJson(bridge.getDevicesJson())).orElse(null);
        String friendlyName = relativeTopic;
        ZigbeeMqttMessageType type = ZigbeeMqttMessageType.DEVICE_STATE;
        Set<String> names = inventory instanceof List<?> list ? unambiguousDeviceNames(list) : null;
        if ((names == null || !names.contains(relativeTopic)) && relativeTopic.endsWith("/availability")) {
            friendlyName = relativeTopic.substring(0, relativeTopic.length() - "/availability".length());
            type = ZigbeeMqttMessageType.DEVICE_AVAILABILITY;
        }
        if (names != null) {
            if (!names.contains(friendlyName)) return null;
        } else if (!validDeviceName(friendlyName) || friendlyName.contains("/")) {
            return null;
        }
        return new ZigbeeMqttSnapshotMessage(message.mqttUsername(), message.baseTopic(), type,
                message.topic(), relativeTopic, friendlyName, message.rawPayload(), message.payload(),
                message.receivedAt(), message.retained());
    }

    private Set<String> unambiguousDeviceNames(List<?> inventory) {
        Set<String> names = new HashSet<>();
        Set<String> ambiguous = new HashSet<>();
        for (Object item : inventory) {
            String name = asString(valueFromMap(item, "friendly_name"));
            if (validDeviceName(name) && !names.add(name)) ambiguous.add(name);
        }
        Map<String, String> owners = new HashMap<>();
        for (String name : names) {
            for (String suffix : List.of("", "/availability", "/set", "/get")) {
                String previous = owners.putIfAbsent(name + suffix, name);
                if (previous != null && !previous.equals(name)) {
                    ambiguous.add(previous);
                    ambiguous.add(name);
                }
            }
        }
        if (!ambiguous.isEmpty()) logger.warn("Neodnoznachnye MQTT imena: otkloneno {}", ambiguous.size());
        names.removeAll(ambiguous);
        return names;
    }

    private boolean validDeviceName(String name) {
        return name != null && !name.isBlank() && name.length() <= zigbeeSettings.getFriendlyNameMaxChars()
                && !"bridge".equals(name) && !name.startsWith("bridge/")
                && name.chars().noneMatch(character -> character < 32 || character == 127
                || character == '#' || character == '+');
    }

    private void applySnapshot(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        touchCoordinator(context, message);
        switch (message.type()) {
            case BRIDGE_STATE -> handleBridgeState(context, message);
            case BRIDGE_INFO -> handleBridgeInfo(context, message);
            case BRIDGE_DEVICES -> handleBridgeDevices(context, message);
            case DEVICE_STATE -> handleDeviceState(context, message);
            case DEVICE_AVAILABILITY -> handleDeviceAvailability(context, message);
            case COMMAND_RESPONSE -> handleCommandResponse(context, message);
            default -> {
            }
        }
    }

    @Transactional
    public ZigbeeCommandPublishResult permitJoin(Integer seconds) {
        return permitJoin(topicSettings.getZigbeeBase(), seconds);
    }

    public int pairingSeconds(Integer seconds) {
        int resolvedSeconds = seconds != null ? seconds : zigbeeSettings.getPermitJoinDefaultSeconds();
        if (resolvedSeconds < 0 || resolvedSeconds > 254) {
            throw new DomainException("bad_request", "Параметр seconds должен быть в диапазоне 0..254");
        }
        return resolvedSeconds;
    }

    private ZigbeeCommandPublishResult permitJoin(String baseTopic, Integer seconds) {
        commandGateway.publishPermitJoin(baseTopic, pairingSeconds(seconds));
        return new ZigbeeCommandPublishResult(
                "permit join command published",
                bridgeTopic(baseTopic, "request/permit_join")
        );
    }

    @Transactional
    public ZigbeeCommandPublishResult setDeviceState(String ieeeAddress, String state) {
        String normalizedState = normalizeState(state);
        return setDeviceProperty(ieeeAddress, "state", normalizedState);
    }

    @Transactional
    public ZigbeeCommandPublishResult setDeviceProperty(String ieeeAddress, String property, Object value) {
        return setDeviceProperty(
                LEGACY_COORDINATOR_ID,
                topicSettings.getZigbeeBase(),
                ieeeAddress,
                property,
                value
        );
    }

    private ZigbeeCommandPublishResult setDeviceProperty(
            Integer coordinatorId,
            String baseTopic,
            String ieeeAddress,
            String property,
            Object value
    ) {
        ZigbeeDeviceSnapshotEntity device = findControllableDevice(coordinatorId, ieeeAddress);
        String normalizedProperty = normalizeProperty(property);
        value=normalizedCommand(coordinatorId,device,normalizedProperty,value);
        commandGateway.publishSet(baseTopic, device.getFriendlyName(), Map.of(normalizedProperty, value));
        return new ZigbeeCommandPublishResult("set command published",baseTopic + "/" + device.getFriendlyName() + "/set");
    }

    private Object normalizedCommand(Integer coordinatorId,ZigbeeDeviceSnapshotEntity device,String normalizedProperty,Object value) {
        if (value == null) {
            throw new DomainException("bad_request", "Поле value обязательно");
        }
        ZigbeeFeatureData feature = findWritableFeature(device, normalizedProperty);
        if (feature == null) {
            throw new DomainException("bad_request", "Свойство Zigbee недоступно для записи");
        }
        if ("binary".equals(feature.type())) {
            String requested = String.valueOf(value);
            if (feature.valueOn() != null && (requested.equalsIgnoreCase("ON") || requested.equalsIgnoreCase(String.valueOf(feature.valueOn())))) value = feature.valueOn();
            else if (feature.valueOff() != null && (requested.equalsIgnoreCase("OFF") || requested.equalsIgnoreCase(String.valueOf(feature.valueOff())))) value = feature.valueOff();
        }
        wateringService.requireGenericCommandAllowed(coordinatorId, device, normalizedProperty, value);
        return value;
    }

    @Transactional
    public ZigbeeCommandPublishResult renameDevice(String ieeeAddress, String friendlyName) {
        return renameDevice(
                LEGACY_COORDINATOR_ID,
                topicSettings.getZigbeeBase(),
                ieeeAddress,
                friendlyName
        );
    }

    private ZigbeeCommandPublishResult renameDevice(
            Integer coordinatorId,
            String baseTopic,
            String ieeeAddress,
            String friendlyName
    ) {
        ZigbeeDeviceSnapshotEntity device = findControllableDevice(coordinatorId, ieeeAddress);
        String nextFriendlyName = normalizeFriendlyName(friendlyName);
        ZigbeeDeviceSnapshotEntity existing = deviceRepository
                .findByCoordinatorIdAndFriendlyName(coordinatorId, nextFriendlyName)
                .orElse(null);
        if (existing != null && !existing.getId().equals(device.getId())) {
            throw new DomainException("conflict", "Имя friendly_name уже используется в этом координаторе");
        }
        commandGateway.publishRename(baseTopic, device.getFriendlyName(), nextFriendlyName);
        return new ZigbeeCommandPublishResult(
                "rename command published",
                bridgeTopic(baseTopic, "request/device/rename")
        );
    }

    private void handleBridgeState(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        ZigbeeBridgeSnapshotEntity bridge = ensureBridge(context, message.receivedAt());
        bridge.setState(asString(valueFromMap(message.payload(), "state")));
        bridge.setUpdatedAt(message.receivedAt());
        bridgeRepository.save(bridge);
    }

    private void handleBridgeInfo(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        ZigbeeBridgeSnapshotEntity bridge = ensureBridge(context, message.receivedAt());
        bridge.setInfoJson(message.rawPayload());
        bridge.setPermitJoin(asBoolean(valueFromMap(message.payload(), "permit_join")));
        bridge.setPermitJoinEnd(asLong(valueFromMap(message.payload(), "permit_join_end")));
        bridge.setVersion(asString(valueFromMap(message.payload(), "version")));
        Object coordinator = valueFromMap(message.payload(), "coordinator");
        bridge.setCoordinatorJson(toJson(coordinator));
        bridge.setCoordinatorIeeeAddress(asString(valueFromMap(coordinator, "ieee_address")));
        bridge.setUpdatedAt(message.receivedAt());
        bridgeRepository.save(bridge);
    }

    private void handleBridgeDevices(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        ZigbeeBridgeSnapshotEntity bridge = ensureBridge(context, message.receivedAt());
        bridge.setDevicesJson(message.rawPayload());

        if (message.payload() instanceof List<?> list) {
            for (Object item : list) storeBridgeDevice(context, bridge, item, message.receivedAt());
        }
        bridge.setUpdatedAt(message.receivedAt());
        bridgeRepository.save(bridge);
    }

    private void storeBridgeDevice(CoordinatorContext context, ZigbeeBridgeSnapshotEntity bridge, Object item, LocalDateTime observed) {
        if (!(item instanceof Map<?, ?>)) return;
        String friendlyName = asString(valueFromMap(item, "friendly_name"));
        if (!validDeviceName(friendlyName)) return;
        String ieee = asString(valueFromMap(item, "ieee_address"));
        var device = upsertDevice(context.coordinatorId(), ieee, friendlyName, observed);
        String type = asString(valueFromMap(item, "type"));
        device.setDeviceType(type);
        device.setSupported(asBoolean(valueFromMap(item, "supported")));
        device.setDisabled(asBoolean(valueFromMap(item, "disabled")));
        device.setCoordinator("Coordinator".equalsIgnoreCase(type));
        device.setBridgeDeviceJson(toJson(item));
        device.setUpdatedAt(observed);
        deviceRepository.save(device);
        if (!device.isCoordinator()) markFirstDeviceSeen(context, observed);
        else if (bridge != null) {
            bridge.setCoordinatorIeeeAddress(device.getIeeeAddress());
            bridge.setCoordinatorJson(toJson(item));
        }
    }

    private String inventoryHash(String raw) {
        if (raw == null) return null;
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(hash.digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    @Transactional(readOnly = true)
    public Integer farmWateringCoordinator(int owner, String route, String ieee) {
        var c = coordinatorRepository.findByBaseTopicAndArchivedAtIsNull(route).orElse(null);
        if (c == null || !c.getUserId().equals(owner) || c.isPushok() || c.isSimulated()) return null;
        var d = deviceRepository.findByCoordinatorIdAndIeeeAddress(c.getId(), ieee).orElse(null);
        return d == null || d.isCoordinator() ? null : c.getId();
    }

    @Transactional(readOnly = true)
    public Map<UUID,String> farmCoordinatorRoutes(Integer owner, Set<String> routes) {
        return coordinatorRepository.findAllByUserIdAndArchivedAtIsNullOrderByCreatedAtAsc(owner).stream()
                .filter(c -> !c.isPushok() && !c.isSimulated() && routes.contains(c.getBaseTopic()))
                .collect(java.util.stream.Collectors.toMap(ZigbeeCoordinatorEntity::getPublicId, ZigbeeCoordinatorEntity::getBaseTopic));
    }

    @Transactional(readOnly = true)
    public ZigbeePairing farmPairing(String route, Integer owner) {
        var c = coordinatorRepository.findByBaseTopicAndArchivedAtIsNull(route).orElse(null);
        if (c == null || !owner.equals(c.getUserId()) || c.isPushok() || c.isSimulated()) return null;
        var bridge = bridgeRepository.findById(c.getId()).orElse(null);
        boolean online = c.getStatus() == ZigbeeCoordinatorStatus.ONLINE && bridge != null && "online".equalsIgnoreCase(bridge.getState());
        return new ZigbeePairing(c.getPublicId(), online ? "online" : "offline",
                bridge == null ? null : bridge.getPermitJoin(), bridge == null ? null : bridge.getPermitJoinEnd(),
                bridge == null ? null : inventoryHash(bridge.getDevicesJson()));
    }

    private static final Set<String> INVENTORY_FIELDS = Set.of("ieee_address", "friendly_name", "type", "supported",
            "disabled", "definition", "manufacturer", "model_id", "power_source", "interview_completed");

    private Map<String,Object> inventoryDevice(Object item) {
        var data = new java.util.LinkedHashMap<String,Object>();
        if (item instanceof Map<?,?> map) {
            for (String key : INVENTORY_FIELDS) if (map.get(key) != null) data.put(key, map.get(key));
        }
        return data;
    }

    @Transactional(readOnly = true)
    public List<Map<String,Object>> farmInventory(AuthenticatedUser owner, UUID id, String expectedHash) {
        var c = findOwnedCoordinator(owner, id);
        var raw = bridgeRepository.findById(c.getId()).map(ZigbeeBridgeSnapshotEntity::getDevicesJson).orElse(null);
        if (raw == null || !expectedHash.equals(inventoryHash(raw)) || !(readJson(raw) instanceof List<?> list))
            throw new DomainException("conflict","Список устройств координатора изменился");
        return list.stream().map(this::inventoryDevice).toList();
    }

    @Transactional
    public void importFarmDevices(AuthenticatedUser owner, UUID id, List<Map<String,Object>> devices, LocalDateTime received) {
        var c = findOwnedCoordinator(owner, id);
        var context = new CoordinatorContext(c.getId(), c.getBaseTopic(), null);
        for (var item : devices) {
            var data = inventoryDevice(item);
            if (asString(data.get("ieee_address")) != null && asString(data.get("ieee_address")).matches("(?i)0x[0-9a-f]{16}"))
                storeBridgeDevice(context, null, data, received);
        }
    }

    @Transactional(readOnly = true)
    public List<ru.growerhub.backend.common.contract.FarmReading> farmReadings(String route, Integer ownerId) {
        var coordinator = coordinatorRepository.findByBaseTopicAndArchivedAtIsNull(route).orElse(null);
        if (coordinator == null || !ownerId.equals(coordinator.getUserId())) return List.of();
        return deviceRepository.findAllByCoordinatorIdOrderByCoordinatorDescFriendlyNameAsc(coordinator.getId())
                .stream().filter(d -> !d.isCoordinator() && d.getIeeeAddress() != null && d.getLastLiveStateAt() != null && d.getLiveStateJson() != null)
                .map(d -> new ru.growerhub.backend.common.contract.FarmReading(route, d.getIeeeAddress(),
                        d.getLastLiveStateAt(), objectMapper.valueToTree(readJson(d.getLiveStateJson())), d.getAvailability())).toList();
    }

    @Transactional
    public void receiveFarmReading(Integer ownerId, ru.growerhub.backend.common.contract.FarmReading reading) {
        var coordinator = coordinatorRepository.findByBaseTopicAndArchivedAtIsNull(reading.route()).orElse(null);
        if (coordinator == null || !ownerId.equals(coordinator.getUserId()) || reading.ieee() == null) return;
        var device = deviceRepository.lockWateringDevice(coordinator.getId(), reading.ieee()).orElse(null);
        if (device == null || device.isCoordinator() || device.getLastLiveStateAt() != null
                && !reading.observedAt().isAfter(device.getLastLiveStateAt())) return;
        String availability = reading.availability();
        if (availability == null || "online".equalsIgnoreCase(availability) || "offline".equalsIgnoreCase(availability))
            device.setAvailability(availability);
        var message = new ZigbeeMqttSnapshotMessage(ZigbeeMqttMessageType.DEVICE_STATE, null, null, device.getFriendlyName(),
                reading.state().toString(), objectMapper.convertValue(reading.state(), Map.class), reading.observedAt());
        recordDeviceState(device, message, null,false);
    }

    private void handleDeviceState(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        if (message.rawPayload() == null || message.rawPayload().isBlank()) {
            return;
        }
        ZigbeeDeviceSnapshotEntity device = upsertDevice(
                context.coordinatorId(),
                null,
                message.friendlyName(),
                message.receivedAt()
        );
        recordDeviceState(device, message, null,true);
        markFirstDeviceSeen(context, message.receivedAt());
    }

    private void recordDeviceState(ZigbeeDeviceSnapshotEntity device, ZigbeeMqttSnapshotMessage message,
            List<ZigbeeDevicePropertyReadingEntity> batch,boolean direct) {
        String previousStateJson = device.getLiveStateJson();
        device.setStateJson(message.rawPayload());
        device.setLastStateAt(message.receivedAt());
        if (!message.retained()) {
            device.setLiveStateJson(message.rawPayload());
            device.setLastLiveStateAt(message.receivedAt());
            var properties = objectMapper.createObjectNode();
            var previousProperties = objectMapper.valueToTree(readJson(device.getLivePropertiesJson()));
            if (previousProperties.isObject()) properties.setAll((com.fasterxml.jackson.databind.node.ObjectNode) previousProperties);
            var live = objectMapper.valueToTree(message.payload());
            live.fields().forEachRemaining(entry -> {
                if (!entry.getValue().isValueNode() || entry.getValue().isNull()) return;
                var saved = properties.path(entry.getKey());
                if (saved.hasNonNull("at") && saved.get("at").asText().compareTo(message.receivedAt().toString()) > 0) return;
                var updated=properties.withObjectProperty(entry.getKey());
                updated.set("value",entry.getValue());
                updated.put("at",message.receivedAt().toString());
                if (direct) {
                    updated.set("directValue",entry.getValue());
                    updated.put("directAt",message.receivedAt().toString());
                }
            });
            device.setLivePropertiesJson(properties.toString());
        }
        device.setUpdatedAt(message.receivedAt());
        deviceRepository.save(device);
        if (!message.retained()) recordDeviceStateHistory(device, message, previousStateJson, batch);
    }

    private void handleDeviceAvailability(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        ZigbeeDeviceSnapshotEntity device = upsertDevice(
                context.coordinatorId(),
                null,
                message.friendlyName(),
                message.receivedAt()
        );
        device.setAvailability(asString(valueFromMap(message.payload(), "state")));
        device.setUpdatedAt(message.receivedAt());
        deviceRepository.save(device);
    }

    private void handleCommandResponse(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        ZigbeeCommandResponseSnapshotEntity response = commandResponseRepository
                .findById(context.coordinatorId())
                .orElseGet(() -> ZigbeeCommandResponseSnapshotEntity.create(
                        context.coordinatorId(),
                        message.receivedAt()
                ));
        response.setTopic(message.topic());
        response.setStatus(asString(valueFromMap(message.payload(), "status")));
        response.setError(asString(valueFromMap(message.payload(), "error")));
        response.setResponseJson(message.rawPayload());
        response.setUpdatedAt(message.receivedAt());
        commandResponseRepository.save(response);
    }

    private ZigbeeBridgeSnapshotEntity ensureBridge(CoordinatorContext context, LocalDateTime now) {
        return bridgeRepository
                .findById(context.coordinatorId())
                .orElseGet(() -> ZigbeeBridgeSnapshotEntity.create(
                        context.coordinatorId(),
                        context.baseTopic(),
                        now
                ));
    }

    private ZigbeeDeviceSnapshotEntity upsertDevice(
            Integer coordinatorId,
            String ieeeAddress,
            String friendlyName,
            LocalDateTime now
    ) {
        if (ieeeAddress != null && !ieeeAddress.isBlank()) {
            ZigbeeDeviceSnapshotEntity byIeee = deviceRepository
                    .findByCoordinatorIdAndIeeeAddress(coordinatorId, ieeeAddress)
                    .orElse(null);
            if (byIeee != null) {
                byIeee.setFriendlyName(friendlyName);
                return byIeee;
            }
        }
        ZigbeeDeviceSnapshotEntity byFriendly = deviceRepository
                .findByCoordinatorIdAndFriendlyName(coordinatorId, friendlyName)
                .orElse(null);
        if (byFriendly != null) {
            if (ieeeAddress != null && !ieeeAddress.isBlank()) {
                byFriendly.setIeeeAddress(ieeeAddress);
            }
            return byFriendly;
        }
        ZigbeeDeviceSnapshotEntity created = ZigbeeDeviceSnapshotEntity.create(coordinatorId, friendlyName, now);
        created.setIeeeAddress(ieeeAddress);
        return created;
    }

    private ZigbeeDeviceSnapshotEntity findControllableDevice(Integer coordinatorId, String ieeeAddress) {
        if (ieeeAddress == null || ieeeAddress.isBlank()) {
            throw new DomainException("bad_request", "Поле ieee_address обязательно");
        }
        ZigbeeDeviceSnapshotEntity device = deviceRepository
                .findByCoordinatorIdAndIeeeAddress(coordinatorId, ieeeAddress)
                .orElse(null);
        if (device == null) {
            throw new DomainException("not_found", "Устройство Zigbee не найдено");
        }
        if (device.isCoordinator()) {
            throw new DomainException("bad_request", "Координатор доступен только для чтения");
        }
        return device;
    }

    private ZigbeeCoordinatorData buildCoordinator(Integer coordinatorId, ZigbeeBridgeSnapshotEntity bridge) {
        ZigbeeDeviceSnapshotEntity coordinator = deviceRepository
                .findByCoordinatorIdAndCoordinatorTrueOrderByIdAsc(coordinatorId).stream()
                .findFirst()
                .orElse(null);
        if (coordinator != null) {
            return new ZigbeeCoordinatorData(
                    coordinator.getIeeeAddress(),
                    coordinator.getFriendlyName(),
                    readJson(coordinator.getBridgeDeviceJson())
            );
        }
        if (bridge == null || bridge.getCoordinatorJson() == null) {
            return null;
        }
        return new ZigbeeCoordinatorData(
                bridge.getCoordinatorIeeeAddress(),
                "Coordinator",
                readJson(bridge.getCoordinatorJson())
        );
    }

    private ZigbeeDeviceData toDeviceData(ZigbeeDeviceSnapshotEntity device) {
        Object bridgeDevice = readJson(device.getBridgeDeviceJson());
        Object state = readJson(device.getLiveStateJson() != null ? device.getLiveStateJson() : device.getStateJson());
        Object definition = valueFromMap(bridgeDevice, "definition");
        List<ZigbeeFeatureData> features = buildFeatures(valueFromMap(definition, "exposes"), state);
        return new ZigbeeDeviceData(
                device.getId(),
                device.getIeeeAddress(),
                device.getFriendlyName(),
                device.getDeviceType(),
                device.getSupported(),
                device.getDisabled(),
                device.isCoordinator(),
                bridgeDevice,
                definition,
                buildImageUrl(definition),
                features,
                features.stream().filter(feature -> hasFeatureAccess(feature, ACCESS_STATE)).toList(),
                features.stream().filter(feature -> hasFeatureAccess(feature, ACCESS_SET)).toList(),
                state,
                device.getLastLiveStateAt() != null ? device.getAvailability() : null,
                device.getLastLiveStateAt(),
                device.getUpdatedAt(),
                wateringService.capabilities(device.getCoordinatorId(), device.getIeeeAddress())
        );
    }

    private List<ZigbeeFeatureData> buildFeatures(Object exposes, Object state) {
        List<ZigbeeFeatureData> features = new ArrayList<>();
        Map<?, ?> stateMap = state instanceof Map<?, ?> map ? map : Map.of();
        collectFeatures(exposes, stateMap, features);
        return features;
    }

    private void collectFeatures(Object exposes, Map<?, ?> state, List<ZigbeeFeatureData> features) {
        if (!(exposes instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            ZigbeeFeatureData feature = toFeatureData(map, state);
            if (feature.type() != null || feature.name() != null || feature.property() != null) {
                features.add(feature);
            }
            collectFeatures(valueFromMap(map, "features"), state, features);
        }
    }

    private ZigbeeFeatureData toFeatureData(Map<?, ?> feature, Map<?, ?> state) {
        String property = asString(valueFromMap(feature, "property"));
        Object value = property != null ? state.get(property) : null;
        return new ZigbeeFeatureData(
                asString(valueFromMap(feature, "type")),
                property,
                asString(valueFromMap(feature, "name")),
                asString(valueFromMap(feature, "label")),
                asString(valueFromMap(feature, "description")),
                asInteger(valueFromMap(feature, "access")),
                asString(valueFromMap(feature, "unit")),
                valueFromMap(feature, "values"),
                valueFromMap(feature, "value_min"),
                valueFromMap(feature, "value_max"),
                valueFromMap(feature, "value_step"),
                valueFromMap(feature, "value_on"),
                valueFromMap(feature, "value_off"),
                valueFromMap(feature, "value_toggle"),
                asString(valueFromMap(feature, "endpoint")),
                value
        );
    }

    private boolean hasFeatureAccess(ZigbeeFeatureData feature, int access) {
        return feature.property() != null
                && feature.access() != null
                && (feature.access() & access) == access;
    }

    private ZigbeeFeatureData findWritableFeature(ZigbeeDeviceSnapshotEntity device, String property) {
        Object bridgeDevice = readJson(device.getBridgeDeviceJson());
        Object definition = valueFromMap(bridgeDevice, "definition");
        return buildFeatures(valueFromMap(definition, "exposes"), null).stream()
                .filter(feature -> property.equals(feature.property()))
                .filter(feature -> hasFeatureAccess(feature, ACCESS_SET))
                .findFirst()
                .orElse(null);
    }

    private String buildImageUrl(Object definition) {
        String icon = asString(valueFromMap(definition, "icon"));
        if (icon != null && icon.startsWith("https://")) {
            return icon;
        }
        String model = asString(valueFromMap(definition, "model"));
        if (model == null) {
            return null;
        }
        String sanitized = model.replaceAll("[:\\s/]+", "-");
        String encoded = URLEncoder.encode(sanitized, StandardCharsets.UTF_8).replace("+", "%20");
        return DEVICE_IMAGE_BASE_URL + encoded + ".png";
    }

    private ZigbeeCommandResponseData toCommandResponseData(ZigbeeCommandResponseSnapshotEntity response) {
        return new ZigbeeCommandResponseData(
                response.getTopic(),
                response.getStatus(),
                response.getError(),
                readJson(response.getResponseJson()),
                response.getUpdatedAt()
        );
    }

    private void recordDeviceStateHistory(
            ZigbeeDeviceSnapshotEntity device,
            ZigbeeMqttSnapshotMessage message,
            String previousStateJson,
            List<ZigbeeDevicePropertyReadingEntity> batch
    ) {
        if (!(message.payload() instanceof Map<?, ?> map)) {
            return;
        }
        Map<?, ?> previousState = readHistoryState(previousStateJson);
        Map<String, NumericHistoryCheckpoint> checkpoints = readHistoryCheckpoints(
                device.getHistoryCheckpointJson()
        );
        boolean deviceStateChanged = historyPropertyChanged(map, previousState, "state");
        List<HistoryProperty> selected = new ArrayList<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String property = entry.getKey() != null ? entry.getKey().toString().trim() : null;
            Object value = entry.getValue();
            if (property == null || property.isBlank() || !isPrimitiveHistoryValue(value)) {
                continue;
            }
            String canonicalProperty = canonicalHistoryProperty(property);
            if (historySettings.getIgnoredProperties().contains(canonicalProperty)) {
                continue;
            }
            if (historySettings.getEventProperties().contains(canonicalProperty)) {
                selected.add(new HistoryProperty(property, canonicalProperty, value, false));
                continue;
            }
            Object previousValue = previousHistoryValue(previousState, property, canonicalProperty);
            boolean previousPresent = previousState.containsKey(property)
                    || previousState.containsKey(canonicalProperty);
            if (value instanceof Number number) {
                if (shouldRecordNumericHistory(
                        canonicalProperty,
                        number,
                        previousValue,
                        checkpoints.get(canonicalProperty),
                        message.receivedAt(),
                        deviceStateChanged
                )) {
                    selected.add(new HistoryProperty(property, canonicalProperty, value, true));
                }
                continue;
            }
            if (!previousPresent || !historyValuesEqual(value, previousValue)) {
                selected.add(new HistoryProperty(property, canonicalProperty, value, false));
            }
        }
        if (selected.isEmpty()) {
            return;
        }

        ZigbeeDeviceStateEventEntity event = ZigbeeDeviceStateEventEntity.create(device.getCoordinatorId());
        event.setDeviceSnapshot(device);
        event.setIeeeAddress(device.getIeeeAddress());
        event.setFriendlyName(device.getFriendlyName());
        event.setTs(message.receivedAt());
        event.setRawStateJson(message.rawPayload());
        event.setCreatedAt(message.receivedAt());
        stateEventRepository.save(event);

        List<ZigbeeDevicePropertyReadingEntity> readings = new ArrayList<>();
        for (HistoryProperty item : selected) {
            ZigbeeDevicePropertyReadingEntity reading = ZigbeeDevicePropertyReadingEntity.create(
                    device.getCoordinatorId()
            );
            reading.setStateEvent(event);
            reading.setDeviceSnapshot(device);
            reading.setIeeeAddress(device.getIeeeAddress());
            reading.setFriendlyName(device.getFriendlyName());
            reading.setProperty(item.property());
            reading.setTs(message.receivedAt());
            reading.setCreatedAt(message.receivedAt());
            applyHistoryValue(reading, item.value());
            readings.add(reading);
            if (item.numeric()) {
                NumericHistoryCheckpoint checkpoint = checkpoints.get(item.checkpointKey());
                if (checkpoint == null || message.receivedAt().isAfter(checkpoint.ts())) {
                    checkpoints.put(
                            item.checkpointKey(),
                            new NumericHistoryCheckpoint(
                                    message.receivedAt(),
                                    ((Number) item.value()).doubleValue()
                            )
                    );
                }
            }
        }
        if (batch == null) propertyReadingRepository.saveAll(readings);
        else batch.addAll(readings);
        if (selected.stream().anyMatch(HistoryProperty::numeric)) {
            device.setHistoryCheckpointJson(toHistoryCheckpointsJson(checkpoints));
        }
    }

    private void insertHistoryBatch(List<ZigbeeDevicePropertyReadingEntity> readings) {
        if (readings.isEmpty()) return;
        var insert = entityManager.createNativeQuery(
                "INSERT INTO zigbee_device_property_readings (coordinator_id, state_event_id, device_snapshot_id, "
                        + "ieee_address, friendly_name, property, ts, value_numeric, value_text, value_boolean, created_at) VALUES "
                        + String.join(",", Collections.nCopies(readings.size(), "(?,?,?,?,?,?,?,?,?,?,?)")));
        int parameter = 1;
        for (ZigbeeDevicePropertyReadingEntity reading : readings) {
            insert.setParameter(parameter++, reading.getCoordinatorId());
            insert.setParameter(parameter++, reading.getStateEvent().getId());
            insert.setParameter(parameter++, reading.getDeviceSnapshot().getId());
            insert.setParameter(parameter++, reading.getIeeeAddress());
            insert.setParameter(parameter++, reading.getFriendlyName());
            insert.setParameter(parameter++, reading.getProperty());
            insert.setParameter(parameter++, reading.getTs());
            insert.setParameter(parameter++, new TypedParameterValue<>(StandardBasicTypes.DOUBLE, reading.getValueNumeric()));
            insert.setParameter(parameter++, new TypedParameterValue<>(StandardBasicTypes.STRING, reading.getValueText()));
            insert.setParameter(parameter++, new TypedParameterValue<>(StandardBasicTypes.BOOLEAN, reading.getValueBoolean()));
            insert.setParameter(parameter++, reading.getCreatedAt());
        }
        insert.executeUpdate();
    }

    private Map<?, ?> readHistoryState(String json) {
        Object value = readJson(json);
        return value instanceof Map<?, ?> map ? map : Map.of();
    }

    private Map<String, NumericHistoryCheckpoint> readHistoryCheckpoints(String json) {
        Object value = readJson(json);
        if (!(value instanceof Map<?, ?> map)) {
            return new HashMap<>();
        }
        Map<String, NumericHistoryCheckpoint> result = new HashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            try {
                if (entry.getValue() instanceof Map<?, ?> checkpointMap) {
                    Object ts = checkpointMap.get("ts");
                    Object checkpointValue = checkpointMap.get("value");
                    if (ts != null) {
                        Double numericValue = checkpointValue instanceof Number number
                                ? number.doubleValue()
                                : null;
                        result.put(
                                entry.getKey().toString(),
                                new NumericHistoryCheckpoint(LocalDateTime.parse(ts.toString()), numericValue)
                        );
                    }
                } else {
                    result.put(
                            entry.getKey().toString(),
                            new NumericHistoryCheckpoint(
                                    LocalDateTime.parse(entry.getValue().toString()),
                                    null
                            )
                    );
                }
            } catch (RuntimeException ignored) {
                // Nekorrektnaja checkpoint-zapis' ne dolzhna ostanavlivat' MQTT ingestion.
            }
        }
        return result;
    }

    private String toHistoryCheckpointsJson(Map<String, NumericHistoryCheckpoint> checkpoints) {
        Map<String, Object> payload = new LinkedHashMap<>();
        checkpoints.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> payload.put(
                        entry.getKey(),
                        toHistoryCheckpointPayload(entry.getValue())
                ));
        return toJson(payload);
    }

    private Map<String, Object> toHistoryCheckpointPayload(NumericHistoryCheckpoint checkpoint) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ts", checkpoint.ts().toString());
        if (checkpoint.value() != null) {
            payload.put("value", checkpoint.value());
        }
        return payload;
    }

    private Object previousHistoryValue(Map<?, ?> previousState, String property, String canonicalProperty) {
        if (previousState.containsKey(property)) {
            return previousState.get(property);
        }
        return previousState.get(canonicalProperty);
    }

    private boolean historyPropertyChanged(Map<?, ?> currentState, Map<?, ?> previousState, String property) {
        if (!currentState.containsKey(property)) {
            return false;
        }
        return !previousState.containsKey(property)
                || !historyValuesEqual(currentState.get(property), previousState.get(property));
    }

    private boolean shouldRecordNumericHistory(
            String property,
            Number current,
            Object previous,
            NumericHistoryCheckpoint checkpoint,
            LocalDateTime receivedAt,
            boolean force
    ) {
        if (force) {
            return true;
        }
        boolean intervalDue = checkpoint == null
                || !receivedAt.isBefore(
                        checkpoint.ts().plusSeconds(historySettings.numericIntervalSeconds(property))
                );
        if (intervalDue) {
            return true;
        }
        if (receivedAt.isBefore(
                checkpoint.ts().plusSeconds(Math.max(1, historySettings.getNumericChangeMinIntervalSeconds()))
        )) {
            return false;
        }
        Double baseline = checkpoint.value();
        if (baseline == null && previous instanceof Number previousNumber) {
            baseline = previousNumber.doubleValue();
        }
        if (baseline == null) {
            return true;
        }
        double change = Math.abs(current.doubleValue() - baseline);
        return change >= historySettings.numericChangeThreshold(property);
    }

    private boolean historyValuesEqual(Object first, Object second) {
        if (first instanceof Number firstNumber && second instanceof Number secondNumber) {
            return Double.compare(firstNumber.doubleValue(), secondNumber.doubleValue()) == 0;
        }
        return Objects.equals(first, second);
    }

    private String canonicalHistoryProperty(String property) {
        return property.trim().toLowerCase(Locale.ROOT);
    }

    private boolean isPrimitiveHistoryValue(Object value) {
        return value instanceof Number || value instanceof Boolean || value instanceof CharSequence;
    }

    private void applyHistoryValue(ZigbeeDevicePropertyReadingEntity reading, Object value) {
        if (value instanceof Number number) {
            reading.setValueNumeric(number.doubleValue());
            reading.setValueText(value.toString());
            return;
        }
        if (value instanceof Boolean bool) {
            reading.setValueBoolean(bool);
            reading.setValueText(value.toString());
            return;
        }
        reading.setValueText(value != null ? value.toString().replace("\u0000", "") : null);
    }

    private Double normalizedHistoryValue(ZigbeeDevicePropertyReadingEntity row) {
        if (row.getValueNumeric() != null) {
            return row.getValueNumeric();
        }
        if (row.getValueBoolean() != null) {
            return row.getValueBoolean() ? 1.0 : 0.0;
        }
        String text = row.getValueText();
        if (text == null) {
            return null;
        }
        String normalized = text.trim().toLowerCase();
        if ("on".equals(normalized) || "true".equals(normalized) || "running".equals(normalized)) {
            return 1.0;
        }
        if ("off".equals(normalized)
                || "false".equals(normalized)
                || "idle".equals(normalized)
                || "stopped".equals(normalized)
                || "completed".equals(normalized)) {
            return 0.0;
        }
        return null;
    }

    private String rawHistoryValue(ZigbeeDevicePropertyReadingEntity row) {
        if (row.getValueText() != null) {
            return row.getValueText();
        }
        if (row.getValueBoolean() != null) {
            return row.getValueBoolean().toString();
        }
        return row.getValueNumeric() != null ? row.getValueNumeric().toString() : null;
    }

    private List<ZigbeeDevicePropertyReadingEntity> downsampleTransitions(
            List<ZigbeeDevicePropertyReadingEntity> points,
            int maxPoints
    ) {
        if (points.size() <= maxPoints) {
            return points;
        }
        int bucketCount = Math.max(1, maxPoints / 2);
        int bucketSize = (int) Math.ceil(points.size() / (double) bucketCount);
        List<ZigbeeDevicePropertyReadingEntity> sampled = new ArrayList<>();
        for (int start = 0; start < points.size(); start += bucketSize) {
            int end = Math.min(points.size() - 1, start + bucketSize - 1);
            sampled.add(points.get(start));
            if (end != start && sampled.size() < maxPoints) {
                sampled.add(points.get(end));
            }
        }
        return sampled;
    }

    private Object readJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception ex) {
            return json;
        }
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return String.valueOf(value);
        }
    }

    private Object valueFromMap(Object payload, String key) {
        if (payload instanceof Map<?, ?> map) {
            return map.get(key);
        }
        return null;
    }

    private String asString(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return text.isBlank() ? null : text;
    }

    private Boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value == null) {
            return null;
        }
        return Boolean.parseBoolean(value.toString());
    }

    private Integer asInteger(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null || value.toString().isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null || value.toString().isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private CoordinatorContext resolveInboundCoordinator(ZigbeeMqttSnapshotMessage message) {
        if (message.mqttUsername() != null && !message.mqttUsername().isBlank()) {
            ZigbeeCoordinatorEntity coordinator = coordinatorRepository
                    .findByMqttUsernameAndArchivedAtIsNull(message.mqttUsername())
                    .orElse(null);
            if (coordinator == null || !coordinator.getBaseTopic().equals(message.baseTopic())) {
                return null;
            }
            return new CoordinatorContext(coordinator.getId(), coordinator.getBaseTopic(), coordinator);
        }

        String legacyBaseTopic = message.baseTopic() != null && !message.baseTopic().isBlank()
                ? message.baseTopic()
                : topicSettings.getZigbeeBase();
        ZigbeeCoordinatorEntity legacy = coordinatorRepository
                .findByBaseTopicAndArchivedAtIsNull(legacyBaseTopic)
                .orElse(null);
        return legacy != null
                ? new CoordinatorContext(legacy.getId(), legacy.getBaseTopic(), legacy)
                : new CoordinatorContext(LEGACY_COORDINATOR_ID, legacyBaseTopic, null);
    }

    private void touchCoordinator(CoordinatorContext context, ZigbeeMqttSnapshotMessage message) {
        ZigbeeCoordinatorEntity coordinator = context.coordinator();
        if (coordinator == null || message.retained()) {
            return;
        }
        LocalDateTime now = message.receivedAt();
        coordinator.setLastSeenAt(now);
        coordinator.setUpdatedAt(now);

        String bridgeState = message.type() == ru.growerhub.backend.zigbee.contract.ZigbeeMqttMessageType.BRIDGE_STATE
                ? asString(valueFromMap(message.payload(), "state"))
                : null;
        if (bridgeState == null && message.type()
                == ru.growerhub.backend.zigbee.contract.ZigbeeMqttMessageType.BRIDGE_STATE) {
            bridgeState = asString(message.payload());
        }
        if (bridgeState != null && "offline".equalsIgnoreCase(bridgeState)) {
            coordinator.setStatus(ZigbeeCoordinatorStatus.OFFLINE);
        } else {
            coordinator.setStatus(ZigbeeCoordinatorStatus.ONLINE);
            if (coordinator.getConnectedAt() == null) {
                coordinator.setConnectedAt(now);
            }
        }
        coordinatorRepository.save(coordinator);
    }

    private void markFirstDeviceSeen(CoordinatorContext context, LocalDateTime seenAt) {
        ZigbeeCoordinatorEntity coordinator = context.coordinator();
        if (coordinator == null || coordinator.getFirstDeviceSeenAt() != null) {
            return;
        }
        coordinator.setFirstDeviceSeenAt(seenAt);
        coordinator.setUpdatedAt(seenAt);
        coordinatorRepository.save(coordinator);
    }

    private ZigbeeCoordinatorEntity findOwnedCoordinator(AuthenticatedUser user, UUID publicId) {
        if (publicId == null) {
            throw new DomainException("not_found", "Координатор не найден");
        }
        return coordinatorRepository
                .findByPublicIdAndUserIdAndArchivedAtIsNull(publicId, user.id())
                .orElseThrow(() -> new DomainException("not_found", "Координатор не найден"));
    }

    private ZigbeeCoordinatorSummary toCoordinatorSummary(ZigbeeCoordinatorEntity coordinator) {
        long deviceCount = deviceRepository.countByCoordinatorIdAndCoordinatorFalse(coordinator.getId());
        var connection = coordinator.isPushok() ? pushokRepository.findById(coordinator.getId()).orElse(null) : null;
        return new ZigbeeCoordinatorSummary(
                coordinator.getPublicId(),
                coordinator.getName(),
                coordinator.getMqttUsername(),
                coordinator.getBaseTopic(),
                coordinator.getStatus(),
                (int) Math.min(Integer.MAX_VALUE, deviceCount),
                coordinator.getLastSeenAt(),
                coordinator.getConnectedAt(),
                coordinator.getFirstDeviceSeenAt(),
                coordinator.getCreatedAt(),
                coordinator.getUpdatedAt(),
                coordinator.getTransportKind(),
                connection == null ? null : connection.getHubId(),
                connection == null ? null : connection.getStatus(),
                connection == null ? null : connection.getLastError()
        );
    }

    private List<ZigbeeOwnedDeviceData> collectCoordinatorDevices(List<ZigbeeCoordinatorEntity> coordinators) {
        List<ZigbeeOwnedDeviceData> result = new ArrayList<>();
        for (ZigbeeCoordinatorEntity coordinator : coordinators) {
            List<ZigbeeDeviceSnapshotEntity> devices = deviceRepository
                    .findAllByCoordinatorIdOrderByCoordinatorDescFriendlyNameAsc(coordinator.getId());
            for (ZigbeeDeviceSnapshotEntity device : devices) {
                result.add(new ZigbeeOwnedDeviceData(
                        coordinator.getId(),
                        coordinator.getPublicId(),
                        coordinator.getName(),
                        toDeviceData(device)
                ));
            }
        }
        return List.copyOf(result);
    }

    private ZigbeeCoordinatorSetup buildSetup(ZigbeeCoordinatorEntity coordinator, String password) {
        String configurationYaml = """
                version: 5
                homeassistant:
                  enabled: false
                frontend:
                  enabled: true
                  host: 127.0.0.1
                  port: 8080
                mqtt:
                  server: '!secret.yaml server'
                  user: '!secret.yaml user'
                  password: '!secret.yaml password'
                  base_topic: '%s'
                  client_id: '%s'
                  reject_unauthorized: true
                serial:
                  port: CHANGE_ME_SERIAL_PORT
                  adapter: CHANGE_ME_ADAPTER
                advanced:
                  network_key: GENERATE
                availability:
                  enabled: true
                """.formatted(coordinator.getBaseTopic(), coordinator.getMqttUsername());
        String secretYaml = """
                server: '%s'
                user: '%s'
                password: '%s'
                """.formatted(
                selfServiceSettings.getMqttServer(),
                coordinator.getMqttUsername(),
                password
        );
        return new ZigbeeCoordinatorSetup(
                selfServiceSettings.getMqttServer(),
                coordinator.getMqttUsername(),
                password,
                coordinator.getMqttUsername(),
                coordinator.getBaseTopic(),
                configurationYaml,
                secretYaml
        );
    }

    private void requireSelfService(AuthenticatedUser user) {
        if (user == null || user.id() == null) {
            throw new DomainException("unauthorized", "Необходимо войти в аккаунт");
        }
        if (!selfServiceSettings.isEnabled() && !user.isDemo()) {
            throw new DomainException("unavailable", "Самостоятельное подключение пока выключено до завершения проверки");
        }
    }

    private void enforceCredentialCooldown(Integer userId, LocalDateTime now) {
        ZigbeeCoordinatorEntity latest = coordinatorRepository
                .findFirstByUserIdOrderByCredentialIssuedAtDesc(userId)
                .orElse(null);
        if (latest != null) {
            enforceCoordinatorCredentialCooldown(latest, now);
        }
    }

    private void enforceCoordinatorCredentialCooldown(ZigbeeCoordinatorEntity coordinator, LocalDateTime now) {
        int cooldownSeconds = Math.max(0, selfServiceSettings.getCredentialCooldownSeconds());
        LocalDateTime issuedAt = coordinator.getCredentialIssuedAt();
        if (cooldownSeconds > 0 && issuedAt != null && issuedAt.plusSeconds(cooldownSeconds).isAfter(now)) {
            throw new DomainException("too_many_requests", "Повторите выпуск данных доступа MQTT позже");
        }
    }

    private String generateMqttUsername() {
        byte[] randomBytes = new byte[16];
        secureRandom.nextBytes(randomBytes);
        return "z2m_" + HexFormat.of().formatHex(randomBytes);
    }

    private String generatePassword() {
        int byteCount = Math.max(32, Math.min(64, selfServiceSettings.getPasswordBytes()));
        byte[] randomBytes = new byte[byteCount];
        secureRandom.nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    private String normalizeCoordinatorName(String name) {
        if (name == null || name.trim().isEmpty()) {
            throw new DomainException("bad_request", "Поле name обязательно");
        }
        String normalized = name.trim();
        if (normalized.length() > 80) {
            throw new DomainException("bad_request", "Поле name не должно быть длиннее 80 символов");
        }
        return normalized;
    }

    private String normalizeState(String state) {
        if (state == null) {
            throw new DomainException("bad_request", "Поле state обязательно");
        }
        String normalized = state.trim().toUpperCase();
        if (!"ON".equals(normalized) && !"OFF".equals(normalized)) {
            throw new DomainException("bad_request", "Поле state должно иметь значение ON или OFF");
        }
        return normalized;
    }

    private String normalizeFriendlyName(String friendlyName) {
        if (friendlyName == null) {
            throw new DomainException("bad_request", "Поле friendly_name обязательно");
        }
        String normalized = friendlyName.trim();
        if (normalized.isBlank()) {
            throw new DomainException("bad_request", "Поле friendly_name обязательно");
        }
        if (!validDeviceName(normalized)) {
            throw new DomainException("bad_request", "Поле friendly_name содержит недопустимые символы");
        }
        return normalized;
    }

    private String normalizeProperty(String property) {
        if (property == null) {
            throw new DomainException("bad_request", "Поле property обязательно");
        }
        String normalized = property.trim();
        if (normalized.isBlank()) {
            throw new DomainException("bad_request", "Поле property обязательно");
        }
        return normalized;
    }

    private String bridgeTopic(String baseTopic, String relative) {
        return baseTopic + "/bridge/" + relative;
    }

    private record CoordinatorContext(
            Integer coordinatorId,
            String baseTopic,
            ZigbeeCoordinatorEntity coordinator
    ) {
    }

    private record HistoryProperty(
            String property,
            String checkpointKey,
            Object value,
            boolean numeric
    ) {
    }

    private record NumericHistoryCheckpoint(LocalDateTime ts, Double value) {
    }

    private enum UnitKind {
        POWER,
        ENERGY
    }

    private record UnitConversion(String unit, double factor) {
    }
}
