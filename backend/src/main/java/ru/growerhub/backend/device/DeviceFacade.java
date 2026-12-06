package ru.growerhub.backend.device;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.growerhub.backend.common.config.device.DeviceClaimSettings;
import ru.growerhub.backend.common.config.device.DeviceMqttSettings;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.device.contract.DeviceAggregate;
import ru.growerhub.backend.device.contract.DeviceAckStore;
import ru.growerhub.backend.device.contract.DeviceBrokerCredentialGateway;
import ru.growerhub.backend.device.contract.DeviceClaimRateLimitException;
import ru.growerhub.backend.device.contract.DeviceClaimRejectedException;
import ru.growerhub.backend.device.contract.DeviceFirmwareStatus;
import ru.growerhub.backend.device.contract.DeviceFirmwareUpdateState;
import ru.growerhub.backend.device.contract.DeviceCredential;
import ru.growerhub.backend.device.contract.DeviceMqttCredential;
import ru.growerhub.backend.device.contract.DeviceServiceEventData;
import ru.growerhub.backend.device.contract.DeviceServiceEventView;
import ru.growerhub.backend.device.contract.DeviceSettingsData;
import ru.growerhub.backend.device.contract.DeviceSettingsUpdate;
import ru.growerhub.backend.device.contract.DeviceShadowState;
import ru.growerhub.backend.device.contract.DeviceSummary;
import ru.growerhub.backend.device.engine.AckCleanupService;
import ru.growerhub.backend.device.engine.DeviceAckService;
import ru.growerhub.backend.device.engine.DeviceIngestionService;
import ru.growerhub.backend.device.engine.DeviceQueryService;
import ru.growerhub.backend.device.engine.DeviceServiceEventService;
import ru.growerhub.backend.device.engine.DeviceShadowStore;
import ru.growerhub.backend.device.jpa.DeviceEntity;
import ru.growerhub.backend.device.jpa.DeviceClaimLimitEntity;
import ru.growerhub.backend.device.jpa.DeviceClaimLimitRepository;
import ru.growerhub.backend.device.jpa.DeviceRepository;
import ru.growerhub.backend.device.jpa.DeviceStateLastEntity;
import ru.growerhub.backend.device.jpa.DeviceStateLastRepository;
import ru.growerhub.backend.device.jpa.MqttAckRepository;
import ru.growerhub.backend.pump.PumpFacade;
import ru.growerhub.backend.pump.contract.PumpView;
import ru.growerhub.backend.plant.PlantFacade;
import ru.growerhub.backend.sensor.SensorFacade;
import ru.growerhub.backend.sensor.contract.SensorMeasurement;
import ru.growerhub.backend.sensor.contract.SensorReadingSummary;
import ru.growerhub.backend.sensor.contract.SensorView;

@Service
public class DeviceFacade {
    private static final Logger logger = LoggerFactory.getLogger(DeviceFacade.class);
    private static final int DEVICE_CREDENTIAL_BYTES = 32;
    private final DeviceRepository deviceRepository;
    private final DeviceClaimLimitRepository deviceClaimLimitRepository;
    private final DeviceStateLastRepository deviceStateLastRepository;
    private final DeviceIngestionService deviceIngestionService;
    private final DeviceQueryService deviceQueryService;
    private final DeviceShadowStore shadowStore;
    private final DeviceAckService ackService;
    private final AckCleanupService ackCleanupService;
    private final MqttAckRepository mqttAckRepository;
    private final DeviceAckStore ackStore;
    private final DeviceServiceEventService deviceServiceEventService;
    private final SensorFacade sensorFacade;
    private final PlantFacade plantFacade;
    private final PumpFacade pumpFacade;
    private final DeviceBrokerCredentialGateway brokerCredentialGateway;
    private final DeviceMqttSettings mqttSettings;
    private final ru.growerhub.backend.device.contract.DeviceBrokerProfile.Sender profileSender;
    private final java.nio.file.Path localProfiles;
    private final boolean localInstallation;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final DeviceClaimSettings claimSettings;
    private final ru.growerhub.backend.user.UserFacade userFacade;
    private final SecureRandom secureRandom = new SecureRandom();

    public DeviceFacade(
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            DeviceRepository deviceRepository,
            DeviceClaimLimitRepository deviceClaimLimitRepository,
            DeviceStateLastRepository deviceStateLastRepository,
            DeviceIngestionService deviceIngestionService,
            DeviceQueryService deviceQueryService,
            DeviceShadowStore shadowStore,
            DeviceAckService ackService,
            AckCleanupService ackCleanupService,
            MqttAckRepository mqttAckRepository,
            DeviceAckStore ackStore,
            DeviceServiceEventService deviceServiceEventService,
            SensorFacade sensorFacade,
            PlantFacade plantFacade,
            @Lazy PumpFacade pumpFacade,
            DeviceBrokerCredentialGateway brokerCredentialGateway,
            DeviceMqttSettings mqttSettings,
            DeviceClaimSettings claimSettings,
            @Lazy ru.growerhub.backend.user.UserFacade userFacade, ru.growerhub.backend.device.contract.DeviceBrokerProfile.Sender profileSender,
            ru.growerhub.backend.common.config.LocalFarmSettings installation,
            @org.springframework.beans.factory.annotation.Value("${deployment.local.profiles-directory}") java.nio.file.Path localProfiles
    ) {
        this.objectMapper = objectMapper;
        this.deviceRepository = deviceRepository;
        this.deviceClaimLimitRepository = deviceClaimLimitRepository;
        this.deviceStateLastRepository = deviceStateLastRepository;
        this.deviceIngestionService = deviceIngestionService;
        this.deviceQueryService = deviceQueryService;
        this.shadowStore = shadowStore;
        this.ackService = ackService;
        this.ackCleanupService = ackCleanupService;
        this.mqttAckRepository = mqttAckRepository;
        this.ackStore = ackStore;
        this.deviceServiceEventService = deviceServiceEventService;
        this.sensorFacade = sensorFacade;
        this.plantFacade = plantFacade;
        this.pumpFacade = pumpFacade;
        this.brokerCredentialGateway = brokerCredentialGateway;
        this.mqttSettings = mqttSettings;
        this.profileSender=profileSender;
        this.localProfiles=localProfiles;
        this.localInstallation=installation.enabled();
        this.claimSettings = claimSettings;
        this.userFacade = userFacade;
    }

    @Transactional(readOnly = true)
    public boolean isSimulatedDevice(String deviceId) {
        return deviceRepository.findByDeviceId(deviceId).map(DeviceEntity::isSimulated).orElse(false);
    }

    @Transactional(readOnly = true)
    public void requirePhysicalTarget(String deviceId) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId)
                .orElseThrow(() -> new DomainException("not_found", "Ustrojstvo ne najdeno"));
        if (device.isSimulated() || userFacade.isDemoOwner(device.getUserId())) {
            throw new DomainException("forbidden", "Demo ne imeet dostupa k MQTT");
        }
    }

    @Transactional
    public DeviceSummary createSimulatedDevice(Integer ownerId, String name) {
        userFacade.requireDemoOwner(ownerId);
        DeviceEntity device = DeviceEntity.create();
        device.initializeSimulation();
        device.setDeviceId("DEMO_" + java.util.UUID.randomUUID().toString().replace("-", ""));
        device.setName(name);
        device.setUserId(ownerId);
        deviceRepository.saveAndFlush(device);
        pumpFacade.ensureDefaultPump(device.getId());
        return deviceQueryService.buildDeviceSummary(device);
    }

    @Transactional
    public void handleSimulatedState(String deviceId, DeviceShadowState state, LocalDateTime now) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId)
                .orElseThrow(() -> new DomainException("not_found", "Demo ustrojstvo ne najdeno"));
        if (!device.isSimulated()) throw new DomainException("forbidden", "Fizicheskoe ustrojstvo");
        userFacade.requireDemoOwner(device.getUserId());
        ingestState(deviceId, state, now);
    }

    @Transactional
    public void seedSimulatedHistory(String deviceId, Map<LocalDateTime, DeviceShadowState> history) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId)
                .orElseThrow(() -> new DomainException("not_found", "Demo ustrojstvo ne najdeno"));
        if (!device.isSimulated()) throw new DomainException("forbidden", "Fizicheskoe ustrojstvo");
        userFacade.requireDemoOwner(device.getUserId());
        Map<LocalDateTime, List<SensorMeasurement>> measurements = new LinkedHashMap<>();
        history.forEach((at, state) -> measurements.put(at, deviceIngestionService.extractMeasurements(deviceId, state, at)));
        List<SensorReadingSummary> summaries = sensorFacade.seedSimulatedHistory(deviceId, measurements);
        plantFacade.recordFromSensorBindings(summaries);
    }

    @Transactional
    public void deleteSimulatedDevices(Integer ownerId) {
        userFacade.requireDemoOwner(ownerId);
        for (DeviceEntity device : deviceRepository.findAllByUserId(ownerId)) {
            if (!device.isSimulated()) throw new DomainException("forbidden", "Fizicheskoe ustrojstvo");
            deleteDevice(device.getDeviceId());
        }
    }

    public Integer findDeviceId(String deviceId) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        return device != null ? device.getId() : null;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void reconcileMqttBrokerAccess() {
        List<String> deviceIds = deviceRepository.findMqttProvisionedDeviceIds();
        int repaired = 0;
        for (String deviceId : deviceIds) {
            try {
                brokerCredentialGateway.reconcileDeviceAccess(deviceId, mqttSettings.getBrokerRole());
                repaired++;
            } catch (DomainException ex) {
                logger.warn("Ne udalos vosstanovit MQTT ACL device_id={} code={}", deviceId, ex.getCode());
            }
        }
        logger.info("MQTT ACL provereny devices={} repaired={}", deviceIds.size(), repaired);
    }

    @Transactional(readOnly = true)
    public boolean authenticateDevice(String deviceId, String rawToken) {
        if (deviceId == null || deviceId.isBlank() || rawToken == null || rawToken.isBlank()) {
            return false;
        }
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device == null || device.isSimulated() || device.getDeviceTokenHash() == null) {
            return false;
        }
        byte[] expected = device.getDeviceTokenHash().getBytes(StandardCharsets.US_ASCII);
        byte[] actual = hashDeviceToken(rawToken).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, actual);
    }

    @Transactional(readOnly = true)
    public boolean canUserAccessDevice(String deviceId, Integer userId) {
        if (deviceId == null || userId == null) {
            return false;
        }
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        return device != null && userId.equals(device.getUserId());
    }

    @Transactional(readOnly=true)
    public void sendBrokerPolicy(String deviceId,ru.growerhub.backend.common.contract.AuthenticatedUser owner,String mode,long revision,String correlation) {
        if (owner==null || !canUserAccessDevice(deviceId,owner.id())) throw new DomainException("not_found","Устройство не найдено");
        requirePhysicalTarget(deviceId);
        profileSender.policy(deviceId,java.util.Map.of("type","broker.policy","mode",mode,"revision",revision,"correlation_id",correlation));
    }

    @Transactional
    public void enrollLocalBroker(String deviceId, ru.growerhub.backend.common.contract.AuthenticatedUser owner, ru.growerhub.backend.device.contract.DeviceBrokerProfile p) {
        if (owner==null || !canUserAccessDevice(deviceId,owner.id())) throw new DomainException("not_found","Устройство не найдено");
        requirePhysicalTarget(deviceId);
        if (p==null || p.v()!=1 || !deviceId.equals(p.deviceId()) || !java.util.Set.of("autonomous","reliability").contains(java.util.Objects.toString(p.mode(),"")) ||
                p.host()==null || !p.host().matches("[A-Za-z0-9.-]{1,95}") || p.port()<1 || p.port()>65535 ||
                p.password()==null || !p.password().matches("[A-Za-z0-9_-]{43}") || p.ca()==null || p.ca().length()>2599 || p.ca().contains("PRIVATE KEY"))
            throw new DomainException("unprocessable","Проверьте персональный профиль этой Grovika");
        try {
            var factory=java.security.cert.CertificateFactory.getInstance("X.509");
            var ca=(java.security.cert.X509Certificate)factory.generateCertificate(new java.io.ByteArrayInputStream(p.ca().getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
            ca.checkValidity();
            if (ca.getBasicConstraints()<0) throw new java.security.cert.CertificateException();
        } catch (java.security.cert.CertificateException ex) { throw new DomainException("unprocessable","В профиле нужен действующий сертификат центра фермы"); }
        var state=getShadowState(deviceId);
        var fw=getFirmwareStatus(deviceId);
        if (fw==null || !fw.online() || state==null || !"cloud".equals(state.brokerMode()) || state.pump()==null || !"off".equalsIgnoreCase(state.pump().status()))
            throw new DomainException("conflict","Дождитесь сообщения обновлённой Grovika и остановки насоса");
        var command=new java.util.LinkedHashMap<String,Object>();
        command.put("type","broker.enroll"); command.put("issued_at",java.time.Instant.now().minusSeconds(2).getEpochSecond());
        command.put("v",1); command.put("mode",p.mode()); command.put("device_id",deviceId); command.put("host",p.host());
        command.put("port",p.port()); command.put("ca",p.ca()); command.put("password",p.password()); command.put("revision",0);
        profileSender.enroll(deviceId,command);
    }
    @Transactional(readOnly=true)
    public byte[] localProfile(String deviceId,ru.growerhub.backend.common.contract.AuthenticatedUser owner) {
        if (!localInstallation || owner==null || !deviceId.matches("GROVIKA_[0-9A-F]{6,12}") || !canUserAccessDevice(deviceId,owner.id()))
            throw new DomainException("not_found","Устройство не найдено");
        var file=localProfiles.resolve(deviceId+".json");
        try {
            if (!java.nio.file.Files.isRegularFile(file,java.nio.file.LinkOption.NOFOLLOW_LINKS) || java.nio.file.Files.size(file)>=4608)
                throw new DomainException("not_found","У этой платы пока нет локального профиля");
            return java.nio.file.Files.readAllBytes(file);
        } catch(java.io.IOException e) { throw new DomainException("conflict","Профиль пока недоступен"); }
    }

    @Transactional(readOnly=true)
    public void prepareLocalProfile(String deviceId,ru.growerhub.backend.common.contract.AuthenticatedUser owner,String mode) {
        if (!localInstallation || owner==null || !owner.isAdmin() || !deviceId.matches("GROVIKA_[0-9A-F]{6}")
                || !canUserAccessDevice(deviceId,owner.id())) throw new DomainException("not_found","Устройство не найдено");
        if (!java.util.Set.of("autonomous","reliability").contains(java.util.Objects.toString(mode,"")))
            throw new DomainException("bad_request","Выберите режим работы платы");
        var request=localProfiles.resolveSibling("requests").resolve(deviceId+"."+mode);
        try {
            java.nio.file.Files.createFile(request);
        } catch(java.nio.file.FileAlreadyExistsException e) {
            // Povtornyj zapros budet obrabotan odin raz.
        } catch(java.io.IOException e) { throw new DomainException("conflict","Служба подготовки локального профиля недоступна"); }
    }

    @Transactional
    public DeviceCredential rotateDeviceCredential(Integer devicePk, Integer userId, boolean admin) {
        DeviceEntity device = requireDevice(devicePk);
        requirePhysicalTarget(device.getDeviceId());
        if (!admin && (userId == null || !userId.equals(device.getUserId()))) {
            throw new DomainException("not_found", "Ustrojstvo ne naideno");
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (device.getDeviceTokenIssuedAt() != null
                && device.getDeviceTokenIssuedAt().plusSeconds(mqttSettings.getCredentialCooldownSeconds()).isAfter(now)) {
            throw new DomainException("too_many_requests", "Povtorite vydachu device token pozhe");
        }
        String rawToken = generateCredential();
        if (device.getMqttProvisionedAt() != null) {
            brokerCredentialGateway.rotateDevice(
                    device.getDeviceId(),
                    rawToken,
                    mqttSettings.getBrokerRole()
            );
            device.setMqttProvisionedAt(now);
        }
        device.setDeviceTokenHash(hashDeviceToken(rawToken));
        device.setDeviceTokenIssuedAt(now);
        deviceRepository.save(device);
        return new DeviceCredential(device.getDeviceId(), rawToken, now);
    }

    @Transactional
    public DeviceMqttCredential provisionMqttDevice(String requestedDeviceId, boolean rotate) {
        String deviceId = normalizeDeviceId(requestedDeviceId);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        DeviceEntity device = deviceRepository.findByDeviceIdForUpdate(deviceId).orElse(null);
        if (device != null && device.isSimulated()) throw new DomainException("forbidden", "Demo has no broker credentials");
        if (device == null) {
            device = DeviceEntity.create();
            device.setDeviceId(deviceId);
            deviceIngestionService.applyDefaults(device, deviceId);
            device = deviceRepository.saveAndFlush(device);
        } else if (device.getMqttProvisionedAt() != null && !rotate) {
            throw new DomainException("conflict", "Устройство уже подготовлено; для перевыпуска укажите rotate=true");
        }

        if (device.getDeviceTokenIssuedAt() != null
                && device.getDeviceTokenIssuedAt().plusSeconds(mqttSettings.getCredentialCooldownSeconds()).isAfter(now)) {
            throw new DomainException("too_many_requests", "Повторите подготовку устройства позже");
        }

        String password = generateCredential();
        if (device.getMqttProvisionedAt() == null) {
            brokerCredentialGateway.provisionDevice(deviceId, password, mqttSettings.getBrokerRole());
        } else {
            brokerCredentialGateway.rotateDevice(deviceId, password, mqttSettings.getBrokerRole());
        }
        device.setDeviceTokenHash(hashDeviceToken(password));
        device.setDeviceTokenIssuedAt(now);
        device.setMqttProvisionedAt(now);
        deviceRepository.save(device);
        return new DeviceMqttCredential(
                deviceId,
                mqttSettings.getPublicHost(),
                mqttSettings.getPublicPort(),
                mqttSettings.isTls(),
                deviceId,
                password,
                deviceId,
                now
        );
    }

    @Transactional(readOnly = true)
    public DeviceSummary getDeviceSummary(Integer deviceId) {
        DeviceEntity device = deviceRepository.findById(deviceId).orElse(null);
        return device != null ? deviceQueryService.buildDeviceSummary(device) : null;
    }

    @Transactional(readOnly = true)
    public DeviceFirmwareStatus getFirmwareStatus(String deviceId) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device == null) {
            return null;
        }
        DeviceShadowState state = shadowStore.getLastState(deviceId);
        String currentVersion = state != null && state.fwVer() != null && !state.fwVer().isBlank()
                ? state.fwVer()
                : device.getCurrentVersion();
        String hardwareProfile = state != null
                && state.hardwareProfile() != null
                && !state.hardwareProfile().isBlank()
                ? state.hardwareProfile()
                : device.getFirmwareHardwareProfile();
        DeviceSummary summary = deviceQueryService.buildDeviceSummary(device);
        return new DeviceFirmwareStatus(
                currentVersion,
                hardwareProfile,
                device.getLatestVersion(),
                device.getFirmwareUrl(),
                parseFirmwareUpdateState(device.getFirmwareUpdateStatus()),
                device.getFirmwareUpdateError(),
                device.getFirmwareUpdateCorrelationId(),
                device.getFirmwareUpdateRequestedAt(),
                device.getFirmwareUpdateCompletedAt(),
                Boolean.TRUE.equals(summary.isOnline())
        );
    }

    @Transactional
    public void markFirmwareUpdate(
            String deviceId,
            String version,
            String firmwareUrl,
            String correlationId,
            LocalDateTime requestedAt
    ) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device == null) {
            throw new DomainException("not_found", "Device not found");
        }
        device.setUpdateAvailable(true);
        device.setLatestVersion(version);
        device.setFirmwareUrl(firmwareUrl);
        device.setFirmwareUpdateStatus(DeviceFirmwareUpdateState.QUEUED.name());
        device.setFirmwareUpdateError(null);
        device.setFirmwareUpdateCorrelationId(correlationId);
        device.setFirmwareUpdateRequestedAt(requestedAt);
        device.setFirmwareUpdateCompletedAt(null);
        deviceRepository.save(device);
    }

    @Transactional
    public void markFirmwareUpdateFailed(
            String deviceId,
            String correlationId,
            String error,
            LocalDateTime completedAt
    ) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device == null || correlationId == null
                || !correlationId.equals(device.getFirmwareUpdateCorrelationId())) {
            return;
        }
        device.setFirmwareUpdateStatus(DeviceFirmwareUpdateState.ERROR.name());
        device.setFirmwareUpdateError(limitFirmwareError(error));
        device.setFirmwareUpdateCompletedAt(completedAt);
        deviceRepository.save(device);
    }

    @Transactional
    public void handleState(String deviceId, DeviceShadowState state, LocalDateTime now) {
        if (isSimulatedDevice(deviceId)) throw new DomainException("forbidden", "MQTT ne menjaet demo");
        ingestState(deviceId, state, now);
        if (state!=null && state.pump()!=null && java.util.Set.of("reliability","cloud","autonomous").contains(java.util.Objects.toString(state.brokerMode(),""))
                && java.util.Set.of("local","cloud").contains(java.util.Objects.toString(state.brokerRoute(),""))) {
            deviceStateLastRepository.findByDeviceId(deviceId).ifPresent(row -> {
                row.directPumpAt=now; row.directPumpStatus="off".equalsIgnoreCase(state.pump().status()) ? "off"
                        : "on".equalsIgnoreCase(state.pump().status()) ? "on" : null;
                row.directBrokerRoute=state.brokerRoute(); row.directPolicyRevision=state.brokerPolicyRevision();
                row.directBrokerHandoff=state.brokerHandoff(); row.directBrokerMode=state.brokerMode();
            });
        }
    }

    @Transactional(readOnly=true)
    public DeviceShadowState.PumpReport directPumpReport(String deviceId) {
        return deviceStateLastRepository.findByDeviceId(deviceId).filter(row -> row.directPumpAt!=null)
                .map(row -> new DeviceShadowState.PumpReport(row.directPumpAt,row.directPumpStatus,row.directBrokerRoute,row.directPolicyRevision,row.directBrokerHandoff,row.directBrokerMode)).orElse(null);
    }

    private void ingestState(String deviceId, DeviceShadowState state, LocalDateTime now) {
        List<SensorMeasurement> measurements = deviceIngestionService.handleState(deviceId, state, now);
        updateFirmwareFromState(deviceId, state, now);
        // Translitem: pri auto-provision garantiruem default pump dlya novogo device.
        Integer devicePk = findDeviceId(deviceId);
        if (devicePk != null) {
            pumpFacade.ensureDefaultPump(devicePk);
            pumpFacade.recordStateByDeviceId(devicePk, state, now);
        }
        pumpFacade.finalizeWateringByDeviceId(deviceId, now);
        List<SensorReadingSummary> summaries = sensorFacade.recordMeasurements(deviceId, measurements, now);
        plantFacade.recordFromSensorBindings(summaries);
    }

    @Transactional(readOnly = true)
    public ru.growerhub.backend.common.contract.FarmReading farmReading(String deviceId, Integer ownerId) {
        if (!canUserAccessDevice(deviceId, ownerId)) return null;
        var snapshot = shadowStore.getSnapshotOrLoad(deviceId);
        if (snapshot == null || snapshot.state() == null || snapshot.updatedAt() == null) return null;
        return new ru.growerhub.backend.common.contract.FarmReading("gh/dev/" + deviceId, null, snapshot.updatedAt(),
                objectMapper.valueToTree(snapshot.state()), null);
    }

    @Transactional
    public void receiveFarmReading(String deviceId, Integer ownerId, ru.growerhub.backend.common.contract.FarmReading reading) {
        var device = deviceRepository.findByDeviceIdForUpdate(deviceId).orElse(null);
        if (device == null || device.isSimulated() || !ownerId.equals(device.getUserId())) return;
        var prior = deviceStateLastRepository.findByDeviceId(deviceId).orElse(null);
        if (prior != null && prior.getUpdatedAt() != null && !reading.observedAt().isAfter(prior.getUpdatedAt())) return;
        var state = objectMapper.convertValue(reading.state(), DeviceShadowState.class);
        if ("cloud".equals(state.brokerRoute())) return;
        var measurements = deviceIngestionService.handleState(deviceId, state, reading.observedAt());
        plantFacade.recordFromSensorBindings(sensorFacade.recordMeasurements(deviceId, measurements, reading.observedAt()));
    }

    @Transactional
    public void handleAck(
            String deviceId,
            String correlationId,
            String result,
            String status,
            Map<String, Object> payloadMap,
            LocalDateTime receivedAt,
            LocalDateTime expiresAt
    ) {
        if (isSimulatedDevice(deviceId)) throw new DomainException("forbidden", "MQTT ne menjaet demo");
        ackService.upsertAck(deviceId, correlationId, result, status, payloadMap, receivedAt, expiresAt);
        updateFirmwareFromAck(deviceId, correlationId, result, status, payloadMap, receivedAt);
        touchLastSeen(deviceId, receivedAt);
    }

    @Transactional
    public void handleServiceEvent(String deviceId, DeviceServiceEventData event, LocalDateTime receivedAt) {
        if (isSimulatedDevice(deviceId)) throw new DomainException("forbidden", "MQTT ne menjaet demo");
        deviceServiceEventService.recordEvent(deviceId, event, receivedAt);
    }

    // Translitem: facade-orientirovannaya ochistka ACK v tranzakcii dlya scheduled worker.
    @Transactional
    public int cleanupExpiredAcks() {
        return ackCleanupService.cleanupExpired();
    }

    @Transactional
    public void touchLastSeen(String deviceId, LocalDateTime now) {
        if (isSimulatedDevice(deviceId)) throw new DomainException("forbidden", "MQTT cannot update demo");
        DeviceStateLastEntity record = deviceStateLastRepository.findByDeviceId(deviceId).orElse(null);
        if (record == null) {
            record = DeviceStateLastEntity.create();
            record.setDeviceId(deviceId);
            record.setStateJson("{}");
        }
        record.setUpdatedAt(now);
        deviceStateLastRepository.save(record);

        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device != null) {
            device.setLastSeen(now);
            deviceRepository.save(device);
        }
    }

    @Transactional(readOnly = true)
    public DeviceShadowState getShadowState(String deviceId) {
        DeviceShadowStore.DeviceSnapshot snapshot = shadowStore.getSnapshotOrLoad(deviceId);
        return snapshot != null ? snapshot.state() : null;
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public void updateManualWateringState(
            String deviceId,
            DeviceShadowState.ManualWateringState manualState,
            LocalDateTime updatedAt
    ) {
        DeviceShadowState state = new DeviceShadowState(
                manualState,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
        shadowStore.updateFromStateAndPersist(deviceId, state, updatedAt);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getManualWateringView(String deviceId) {
        return shadowStore.getManualWateringView(deviceId);
    }

    @Transactional
    public DeviceSettingsData getSettings(String deviceId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        DeviceEntity device = deviceIngestionService.ensureDeviceExists(deviceId, now);
        if (device == null) {
            device = DeviceEntity.create();
            device.setDeviceId(deviceId);
            device.setName(deviceIngestionService.defaultName(deviceId));
            device.setLastSeen(now);
            deviceIngestionService.applyDefaults(device, deviceId);
            deviceRepository.save(device);
        }
        return new DeviceSettingsData(
                defaultDouble(device.getTargetMoisture(), deviceIngestionService.defaultTargetMoisture()),
                defaultInteger(device.getWateringDuration(), deviceIngestionService.defaultWateringDuration()),
                defaultInteger(device.getWateringTimeout(), deviceIngestionService.defaultWateringTimeout()),
                defaultInteger(device.getLightOnHour(), deviceIngestionService.defaultLightOnHour()),
                defaultInteger(device.getLightOffHour(), deviceIngestionService.defaultLightOffHour()),
                defaultInteger(device.getLightDuration(), deviceIngestionService.defaultLightDuration()),
                defaultBoolean(device.getUpdateAvailable(), deviceIngestionService.defaultUpdateAvailable())
        );
    }

    @Transactional
    public void updateSettings(String deviceId, DeviceSettingsUpdate update) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device == null) {
            throw new DomainException("not_found", "Device not found");
        }
        device.setTargetMoisture(update.targetMoisture());
        device.setWateringDuration(update.wateringDuration());
        device.setWateringTimeout(update.wateringTimeout());
        device.setLightOnHour(update.lightOnHour());
        device.setLightOffHour(update.lightOffHour());
        device.setLightDuration(update.lightDuration());
        deviceRepository.save(device);
    }

    @Transactional(readOnly = true)
    public List<DeviceSummary> listDevices() {
        return deviceQueryService.listDevices();
    }

    @Transactional(readOnly = true)
    public List<DeviceSummary> listMyDevices(Integer userId) {
        return deviceQueryService.listMyDevices(userId);
    }

    @Transactional(readOnly = true)
    public List<DeviceSummary> listAdminDevices() {
        return deviceQueryService.listAdminDevices();
    }

    @Transactional(readOnly = true)
    public Map<Integer, List<DeviceServiceEventView>> listRecentServiceEventsByDeviceIds(List<Integer> deviceIds, int limitPerDevice) {
        return deviceServiceEventService.listRecentByDeviceIds(deviceIds, limitPerDevice);
    }

    @Transactional(noRollbackFor = DeviceClaimRejectedException.class)
    public DeviceAggregate claimDevice(String requestedDeviceId, Integer userId) {
        if (userId == null) {
            throw new DomainException("unauthorized", "Требуется авторизация");
        }
        if (userFacade.isDemoOwner(userId)) throw new DomainException("forbidden", "Demo cannot claim devices");
        String deviceId = normalizeDeviceId(requestedDeviceId);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        deviceRepository.lockUserForDeviceClaim(userId);
        DeviceClaimLimitEntity limit = deviceClaimLimitRepository.findById(userId).orElse(null);
        if (limit != null && limit.isRestricted()) {
            consumeRestrictedAttempt(limit, now);
        }

        DeviceEntity device = deviceRepository.findByDeviceIdForUpdate(deviceId).orElse(null);
        if (device == null) {
            var admin=localInstallation ? userFacade.getAuthUser(userId) : null;
            if (admin==null || !"admin".equals(admin.role()) || !deviceId.matches("GROVIKA_[0-9A-F]{6}")) {
                recordFailedClaim(limit, userId, now);
                throw new DeviceClaimRejectedException("not_found", "Устройство не найдено");
            }
            device=DeviceEntity.create();
            device.setDeviceId(deviceId);
            deviceIngestionService.applyDefaults(device,deviceId);
            device=deviceRepository.saveAndFlush(device);
        }

        if (device.isSimulated()) throw new DomainException("forbidden", "Demo device cannot be claimed");
        Integer ownerId = device.getUserId();
        if (ownerId != null && !ownerId.equals(userId)) {
            recordFailedClaim(limit, userId, now);
            throw new DeviceClaimRejectedException(
                    "conflict",
                    "Устройство уже используется другим пользователем — обратитесь к администратору"
            );
        }
        if (ownerId != null) {
            return buildAggregate(deviceQueryService.buildDeviceSummary(device));
        }

        device.setUserId(userId);
        deviceRepository.save(device);
        deviceClaimLimitRepository.deleteById(userId);
        DeviceSummary summary = deviceQueryService.buildDeviceSummary(device);
        pumpFacade.ensureDefaultPump(summary.id());
        return buildAggregate(summary);
    }

    @Transactional
    public DeviceSummary unassignForUser(Integer deviceId, Integer userId) {
        DeviceEntity device = requireDevice(deviceId);
        Integer ownerId = device.getUserId();
        if (ownerId == null || !ownerId.equals(userId)) {
            throw new DomainException("not_found", "ustrojstvo ne najdeno");
        }
        requirePhysicalTarget(device.getDeviceId());
        device.setUserId(null);
        deviceRepository.save(device);
        return deviceQueryService.buildDeviceSummary(device);
    }

    @Transactional
    public DeviceAggregate unassignForUserAggregate(Integer deviceId, Integer userId) {
        DeviceSummary summary = unassignForUser(deviceId, userId);
        if (summary != null) {
            pumpFacade.ensureDefaultPump(summary.id());
        }
        return buildAggregate(summary);
    }

    @Transactional
    public DeviceSummary adminAssign(Integer deviceId, Integer userId) {
        DeviceEntity device = requireDevice(deviceId);
        requirePhysicalTarget(device.getDeviceId());
        if (userFacade.isDemoOwner(userId)) throw new DomainException("forbidden", "Physical device cannot belong to demo");
        device.setUserId(userId);
        deviceRepository.save(device);
        return deviceQueryService.buildDeviceSummary(device);
    }

    @Transactional
    public DeviceSummary adminUnassign(Integer deviceId) {
        DeviceEntity device = requireDevice(deviceId);
        requirePhysicalTarget(device.getDeviceId());
        device.setUserId(null);
        deviceRepository.save(device);
        return deviceQueryService.buildDeviceSummary(device);
    }

    @Transactional
    public void deleteDevice(String deviceId) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device == null) {
            throw new DomainException("not_found", "Device not found");
        }
        if (device.getMqttProvisionedAt() != null) {
            brokerCredentialGateway.revokeDevice(deviceId, mqttSettings.getBrokerRole());
        }
        Integer id = device.getId();
        if (id != null) {
            sensorFacade.deleteByDeviceId(id);
            pumpFacade.deleteByDeviceId(id);
            deviceServiceEventService.deleteByDeviceId(id);
        }
        deviceStateLastRepository.deleteByDeviceId(deviceId);
        mqttAckRepository.deleteByDeviceId(deviceId);
        deviceRepository.delete(device);
        shadowStore.remove(deviceId);
        ackStore.remove(deviceId);
    }

    @Transactional
    public void unassignDevicesForUser(Integer userId) {
        if (userFacade.isDemoOwner(userId)) throw new DomainException("forbidden", "Demo lifecycle is managed separately");
        if (userId == null) {
            return;
        }
        List<DeviceEntity> devices = deviceRepository.findAllByUserId(userId);
        for (DeviceEntity device : devices) {
            device.setUserId(null);
        }
        deviceRepository.saveAll(devices);
    }

    private DeviceEntity requireDevice(Integer deviceId) {
        DeviceEntity device = deviceRepository.findById(deviceId).orElse(null);
        if (device == null) {
            throw new DomainException("not_found", "ustrojstvo ne najdeno");
        }
        return device;
    }

    private String hashDeviceToken(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String generateCredential() {
        byte[] randomBytes = new byte[DEVICE_CREDENTIAL_BYTES];
        secureRandom.nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    private String normalizeDeviceId(String requestedDeviceId) {
        return requestedDeviceId != null ? requestedDeviceId.trim().toUpperCase(Locale.ROOT) : "";
    }

    private void consumeRestrictedAttempt(DeviceClaimLimitEntity limit, LocalDateTime now) {
        LocalDateTime blockedUntil = limit.getBlockedUntil();
        if (blockedUntil != null && blockedUntil.isAfter(now)) {
            throw new DeviceClaimRateLimitException(retryAfterSeconds(now, blockedUntil));
        }
        limit.setBlockedUntil(null);

        int attempts = limit.getWindowAttempts();
        LocalDateTime windowStartedAt = limit.getWindowStartedAt();
        if (attempts <= 0 || windowStartedAt == null) {
            limit.setWindowStartedAt(now);
            limit.setWindowAttempts(1);
            limit.setUpdatedAt(now);
            deviceClaimLimitRepository.save(limit);
            return;
        }

        if (attempts == 1) {
            if (!windowStartedAt.plusSeconds(claimSettings.getRestrictedWindowSeconds()).isAfter(now)) {
                limit.setWindowStartedAt(now);
                limit.setWindowAttempts(1);
            } else {
                limit.setWindowAttempts(2);
            }
            limit.setUpdatedAt(now);
            deviceClaimLimitRepository.save(limit);
            return;
        }

        if (windowStartedAt.plusSeconds(claimSettings.getRestrictedWindowSeconds()).isAfter(now)) {
            LocalDateTime retryAt = windowStartedAt.plusSeconds(claimSettings.getRestrictedWindowSeconds());
            throw new DeviceClaimRateLimitException(retryAfterSeconds(now, retryAt));
        }

        LocalDateTime newestAttemptAt = limit.getUpdatedAt();
        if (newestAttemptAt != null
                && newestAttemptAt.plusSeconds(claimSettings.getRestrictedWindowSeconds()).isAfter(now)) {
            limit.setWindowStartedAt(newestAttemptAt);
            limit.setWindowAttempts(2);
        } else {
            limit.setWindowStartedAt(now);
            limit.setWindowAttempts(1);
        }
        limit.setUpdatedAt(now);
        deviceClaimLimitRepository.save(limit);
    }

    private void recordFailedClaim(DeviceClaimLimitEntity limit, Integer userId, LocalDateTime now) {
        DeviceClaimLimitEntity current = limit != null ? limit : DeviceClaimLimitEntity.create(userId, now);
        if (!current.isRestricted()) {
            int failures = current.getFailedAttempts() + 1;
            current.setFailedAttempts(failures);
            if (failures >= claimSettings.getInitialFailureLimit()) {
                current.setRestricted(true);
                current.setBlockedUntil(now.plusSeconds(claimSettings.getBlockSeconds()));
                current.setWindowStartedAt(null);
                current.setWindowAttempts(0);
            }
        }
        current.setUpdatedAt(now);
        deviceClaimLimitRepository.save(current);
    }

    private long retryAfterSeconds(LocalDateTime now, LocalDateTime retryAt) {
        long millis = Duration.between(now, retryAt).toMillis();
        return Math.max(1, (millis + 999) / 1000);
    }

    private void updateFirmwareFromState(String deviceId, DeviceShadowState state, LocalDateTime receivedAt) {
        if (state == null) {
            return;
        }
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device == null) {
            return;
        }
        if (state.hardwareProfile() != null && !state.hardwareProfile().isBlank()) {
            String hardwareProfile = state.hardwareProfile().trim();
            device.setFirmwareHardwareProfile(
                    hardwareProfile.length() <= 64 ? hardwareProfile : hardwareProfile.substring(0, 64));
        }
        if (state.fwVer() == null || state.fwVer().isBlank()) {
            deviceRepository.save(device);
            return;
        }
        String currentVersion = state.fwVer().trim();
        device.setCurrentVersion(currentVersion);
        String targetVersion = device.getLatestVersion();
        if (targetVersion != null && !targetVersion.isBlank()) {
            boolean installed = targetVersion.equals(currentVersion);
            device.setUpdateAvailable(!installed);
            if (installed && device.getFirmwareUpdateCorrelationId() != null) {
                device.setFirmwareUpdateStatus(DeviceFirmwareUpdateState.SUCCESS.name());
                device.setFirmwareUpdateError(null);
                device.setFirmwareUpdateCompletedAt(receivedAt);
            }
        }
        deviceRepository.save(device);
    }

    private void updateFirmwareFromAck(
            String deviceId,
            String correlationId,
            String result,
            String status,
            Map<String, Object> payloadMap,
            LocalDateTime receivedAt
    ) {
        DeviceEntity device = deviceRepository.findByDeviceId(deviceId).orElse(null);
        if (device == null || correlationId == null
                || !correlationId.equals(device.getFirmwareUpdateCorrelationId())) {
            return;
        }
        String normalizedResult = result != null ? result.trim().toLowerCase(Locale.ROOT) : "";
        String normalizedStatus = status != null ? status.trim().toLowerCase(Locale.ROOT) : "";
        if ("error".equals(normalizedResult) || "declined".equals(normalizedResult)
                || "failed".equals(normalizedStatus)) {
            Object reason = payloadMap != null ? payloadMap.get("reason") : null;
            device.setFirmwareUpdateStatus(DeviceFirmwareUpdateState.ERROR.name());
            device.setFirmwareUpdateError(limitFirmwareError(
                    reason != null ? reason.toString() : "device rejected firmware update"));
            device.setFirmwareUpdateCompletedAt(receivedAt);
        } else if ("downloading".equals(normalizedStatus)) {
            device.setFirmwareUpdateStatus(DeviceFirmwareUpdateState.DOWNLOADING.name());
        } else if ("restarting".equals(normalizedStatus)) {
            device.setFirmwareUpdateStatus(DeviceFirmwareUpdateState.RESTARTING.name());
        } else {
            return;
        }
        deviceRepository.save(device);
    }

    private DeviceFirmwareUpdateState parseFirmwareUpdateState(String rawState) {
        if (rawState == null || rawState.isBlank()) {
            return DeviceFirmwareUpdateState.IDLE;
        }
        try {
            return DeviceFirmwareUpdateState.valueOf(rawState.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return DeviceFirmwareUpdateState.IDLE;
        }
    }

    private String limitFirmwareError(String error) {
        String value = error == null || error.isBlank() ? "firmware update failed" : error.trim();
        return value.length() <= 512 ? value : value.substring(0, 512);
    }

    private Double defaultDouble(Double value, double fallback) {
        return value != null ? value : fallback;
    }

    private Integer defaultInteger(Integer value, int fallback) {
        return value != null ? value : fallback;
    }

    private Boolean defaultBoolean(Boolean value, boolean fallback) {
        return value != null ? value : fallback;
    }

    private DeviceAggregate buildAggregate(DeviceSummary summary) {
        DeviceShadowState state = getShadowState(summary.deviceId());
        List<SensorView> sensors = sensorFacade.listByDeviceId(summary.id());
        List<PumpView> pumps = pumpFacade.listByDeviceId(summary.id(), state);
        return new DeviceAggregate(summary, state, sensors, pumps);
    }

}
