package ru.growerhub.backend.automation;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.growerhub.backend.automation.contract.AutomationData;
import ru.growerhub.backend.automation.contract.WateringPlanData;
import ru.growerhub.backend.automation.contract.WeatherForecastData;
import ru.growerhub.backend.automation.contract.WeatherForecastGateway;
import ru.growerhub.backend.common.config.automation.WeatherSettings;
import ru.growerhub.backend.demo.DemoFacade;
import org.springframework.beans.factory.ObjectProvider;
import ru.growerhub.backend.automation.engine.WateringPlanEngine;
import ru.growerhub.backend.automation.engine.RuleService;
import ru.growerhub.backend.automation.engine.ControlService;
import ru.growerhub.backend.automation.engine.FarmExecutionService;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.automation.engine.FarmCoordinatorPairing;
import ru.growerhub.backend.zigbee.contract.ZigbeePairing;
import ru.growerhub.backend.zigbee.contract.ZigbeeCoordinatorSummary;
import ru.growerhub.backend.zigbee.contract.ZigbeeCommandPublishResult;
import ru.growerhub.backend.automation.engine.FarmConfigurationService;
import ru.growerhub.backend.automation.engine.FarmReleaseService;
import ru.growerhub.backend.automation.engine.FarmTransferService;
import ru.growerhub.backend.automation.engine.FarmActivityService;
import ru.growerhub.backend.automation.contract.FarmExecutionData;
import ru.growerhub.backend.automation.contract.ControlData;
import ru.growerhub.backend.automation.contract.RuleData;
import ru.growerhub.backend.common.config.automation.WateringPlanSettings;
import ru.growerhub.backend.automation.jpa.AutomationActionLogEntity;
import ru.growerhub.backend.automation.jpa.AutomationActionLogRepository;
import ru.growerhub.backend.automation.jpa.AutomationBoxEntity;
import ru.growerhub.backend.automation.jpa.AutomationBoxPlantEntity;
import ru.growerhub.backend.automation.jpa.AutomationBoxPlantRepository;
import ru.growerhub.backend.automation.jpa.AutomationBoxRepository;
import ru.growerhub.backend.automation.jpa.AutomationResourceBindingEntity;
import ru.growerhub.backend.automation.jpa.AutomationResourceBindingRepository;
import ru.growerhub.backend.automation.jpa.AutomationRoomEntity;
import ru.growerhub.backend.automation.jpa.AutomationRoomRepository;
import ru.growerhub.backend.automation.jpa.AutomationScenarioConfigEntity;
import ru.growerhub.backend.automation.jpa.AutomationScenarioConfigRepository;
import ru.growerhub.backend.automation.jpa.AutomationScenarioStateEntity;
import ru.growerhub.backend.automation.jpa.AutomationScenarioStateRepository;
import ru.growerhub.backend.common.config.AutomationSettings;
import ru.growerhub.backend.common.config.DemoSettings;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.device.DeviceFacade;
import ru.growerhub.backend.device.contract.DeviceShadowState;
import ru.growerhub.backend.device.contract.DeviceSummary;
import ru.growerhub.backend.plant.PlantFacade;
import ru.growerhub.backend.plant.contract.AdminPlantInfo;
import ru.growerhub.backend.plant.contract.PlantInfo;
import ru.growerhub.backend.pump.PumpFacade;
import ru.growerhub.backend.pump.contract.PumpSessionData;
import ru.growerhub.backend.pump.contract.WateringExchange;
import ru.growerhub.backend.pump.contract.PumpStartResult;
import ru.growerhub.backend.pump.contract.PumpView;
import ru.growerhub.backend.zigbee.contract.ZigbeeWateringData;
import ru.growerhub.backend.sensor.SensorFacade;
import ru.growerhub.backend.sensor.contract.SensorView;
import ru.growerhub.backend.zigbee.ZigbeeFacade;
import ru.growerhub.backend.zigbee.contract.ZigbeeDeviceData;
import ru.growerhub.backend.zigbee.contract.ZigbeeFeatureData;
import ru.growerhub.backend.zigbee.contract.ZigbeeOwnedDeviceData;
import ru.growerhub.backend.zigbee.contract.ZigbeePowerStatistics;
import ru.growerhub.backend.user.UserFacade;

@Service
@Transactional
public class AutomationFacade {
    private static final Logger log = LoggerFactory.getLogger(AutomationFacade.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final AuthenticatedUser SYSTEM_ADMIN = new AuthenticatedUser(0, "admin");
    private static final List<String> ROOM_SCENARIOS = List.of(AutomationData.SCENARIO_ROOM_CLIMATE);
    private static final List<String> BOX_SCENARIOS = List.of(
            AutomationData.SCENARIO_BOX_CLIMATE,
            AutomationData.SCENARIO_LIGHT_SCHEDULE,
            AutomationData.SCENARIO_WATERING
    );
    private static final List<String> GREENHOUSE_ROLES = List.of(
            AutomationData.ROLE_AC_SWITCH,
            AutomationData.ROLE_AIR_TEMPERATURE_SENSOR,
            AutomationData.ROLE_AIR_HUMIDITY_SENSOR,
            AutomationData.ROLE_SOIL_MOISTURE_SENSOR,
            AutomationData.ROLE_LEAK_SENSOR,
            AutomationData.ROLE_EXHAUST_SWITCH,
            AutomationData.ROLE_LIGHT_SWITCH,
            AutomationData.ROLE_WATER_PUMP
    );
    private static final List<String> FARM_ROLES = List.of(AutomationData.ROLE_AC_SWITCH);
    private static final Set<String> POWER_STATISTICS_ROLES = Set.of(
            AutomationData.ROLE_AC_SWITCH,
            AutomationData.ROLE_EXHAUST_SWITCH,
            AutomationData.ROLE_LIGHT_SWITCH
    );
    private static final String STOP_MODE_FIXED_DURATION = "fixed_duration";
    private static final String STOP_MODE_UNTIL_DRAIN = "until_drain";
    private static final String RUNTIME_WATERING_ACTIVE = "watering_session_active";
    private static final String RUNTIME_AC_CONTROL = "ac_control";
    private static final String RUNTIME_AC_CONTROL_STATUS = "ac_control_status";
    private static final String RUNTIME_AC_NEXT_TRANSITION_AT = "ac_next_transition_at";
    private static final String AC_PHASE_IDLE = "idle";
    private static final String AC_PHASE_COOLING = "cooling";
    private static final String AC_PHASE_SWITCHING_ON = "switching_on";
    private static final String AC_PHASE_SWITCHING_OFF = "switching_off";
    private static final String AC_PHASE_DISABLED = "disabled";
    private static final String AC_PHASE_UNAVAILABLE = "unavailable";
    private static final String AC_PHASE_UNEXPECTED_ON = "unexpected_on";
    private static final List<String> LEGACY_WATERING_RUNTIME_KEYS = List.of(
            RUNTIME_WATERING_ACTIVE,
            "watering_phase",
            "session_started_at",
            "phase_started_at",
            "run_accumulated_s",
            "current_run_duration_s"
    );

    private final AutomationRoomRepository roomRepository;
    private final AutomationBoxRepository boxRepository;
    private final AutomationBoxPlantRepository boxPlantRepository;
    private final AutomationResourceBindingRepository resourceRepository;
    private final AutomationScenarioConfigRepository configRepository;
    private final AutomationScenarioStateRepository stateRepository;
    private final AutomationActionLogRepository actionLogRepository;
    private final DeviceFacade deviceFacade;
    private final SensorFacade sensorFacade;
    private final PumpFacade pumpFacade;
    private final java.time.Clock clock;
    private final PlantFacade plantFacade;
    private final ZigbeeFacade zigbeeFacade;
    private final UserFacade userFacade;
    private final AutomationSettings settings;
    private final DemoSettings demoSettings;
    private final ObjectMapper objectMapper;
    private final WateringPlanEngine wateringPlans;
    private final WateringPlanSettings wateringPlanSettings;
    private final WeatherSettings weatherSettings;
    private final WeatherForecastGateway weatherForecast;
    private final ObjectProvider<DemoFacade> demos;
    private final RuleService rules;
    private final ControlService controls;
    private final FarmExecutionService execution;
    private final FarmCoordinatorPairing pairing;
    private final ru.growerhub.backend.automation.engine.FarmManualCommands manualCommands;
    private final ru.growerhub.backend.auth.AuthFacade homeAuth;
    private final int readingBatchSize;
    private final java.time.Duration readingClockTolerance;
    private final FarmConfigurationService farmConfiguration;
    private final FarmReleaseService farmReleases;
    private final FarmTransferService farmTransfer;
    private final FarmActivityService activity;
    private final FarmExecutionData.PairingGateway pairingGateway;

    public AutomationFacade(
            @org.springframework.context.annotation.Lazy ru.growerhub.backend.auth.AuthFacade homeAuth,
            @org.springframework.beans.factory.annotation.Value("${deployment.local.reading-batch-size}") int readingBatchSize,
            @org.springframework.beans.factory.annotation.Value("${deployment.local.reading-clock-tolerance}") java.time.Duration readingClockTolerance,
            FarmCoordinatorPairing pairing,
            ru.growerhub.backend.automation.engine.FarmManualCommands manualCommands,
            AutomationRoomRepository roomRepository,
            AutomationBoxRepository boxRepository,
            AutomationBoxPlantRepository boxPlantRepository,
            AutomationResourceBindingRepository resourceRepository,
            AutomationScenarioConfigRepository configRepository,
            AutomationScenarioStateRepository stateRepository,
            AutomationActionLogRepository actionLogRepository,
            DeviceFacade deviceFacade,
            SensorFacade sensorFacade,
            PumpFacade pumpFacade,
            PlantFacade plantFacade,
            ZigbeeFacade zigbeeFacade,
            UserFacade userFacade,
            AutomationSettings settings,
            DemoSettings demoSettings,
            ObjectMapper objectMapper,
            java.time.Clock clock,
            WateringPlanEngine wateringPlans,
            WateringPlanSettings wateringPlanSettings,
            WeatherSettings weatherSettings, WeatherForecastGateway weatherForecast, ObjectProvider<DemoFacade> demos, RuleService rules, ControlService controls, FarmExecutionService execution, FarmConfigurationService farmConfiguration, FarmReleaseService farmReleases, FarmExecutionData.PairingGateway pairingGateway, FarmTransferService farmTransfer,
            FarmActivityService activity
    ) {
        this.homeAuth = homeAuth;
        this.pairing = pairing;
        this.manualCommands = manualCommands;
        this.readingBatchSize = readingBatchSize;
        this.readingClockTolerance = readingClockTolerance;
        this.roomRepository = roomRepository;
        this.boxRepository = boxRepository;
        this.boxPlantRepository = boxPlantRepository;
        this.resourceRepository = resourceRepository;
        this.configRepository = configRepository;
        this.stateRepository = stateRepository;
        this.actionLogRepository = actionLogRepository;
        this.deviceFacade = deviceFacade;
        this.sensorFacade = sensorFacade;
        this.pumpFacade = pumpFacade;
        this.plantFacade = plantFacade;
        this.zigbeeFacade = zigbeeFacade;
        this.userFacade = userFacade;
        this.settings = settings;
        this.demoSettings = demoSettings;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.wateringPlans = wateringPlans;
        this.wateringPlanSettings = wateringPlanSettings;
        this.weatherSettings = weatherSettings; this.weatherForecast = weatherForecast; this.demos = demos;
        this.rules = rules;
        this.controls = controls;
        this.execution = execution;
        this.farmConfiguration = farmConfiguration;
        this.farmReleases=farmReleases;
        this.pairingGateway=pairingGateway;
        this.farmTransfer=farmTransfer;
        this.activity=activity;
    }

    @Transactional(readOnly = true)
    public FarmExecutionData.Status farmExecution(int id, AuthenticatedUser user) {
        return execution.status(id, user);
    }
    public java.nio.file.Path farmReleaseFile(int id,String link,UUID generation,String file) {
        execution.releaseAccess(id,link,generation);
        return farmReleases.artifact(file);
    }
    public com.fasterxml.jackson.databind.node.ObjectNode localSoftware(int id,AuthenticatedUser user,String action,String release) {
        if (!execution.localEnabled() || user==null || !user.isAdmin()) throw new DomainException("forbidden","Нужен локальный владелец установки");
        var f=execution.ownedRecord(id,user);
        var online=execution.updatesOnline() && f.nodeToken!=null;
        return (action==null ? farmReleases.status() : farmReleases.request(f,action,release,online)).put("onlineCheck",online);
    }
    @Transactional
    public FarmExecutionData.Status planFarmExecution(int id, AuthenticatedUser user, FarmExecutionData.Plan request) {
        return execution.plan(id, user, request);
    }
    @Transactional
    public FarmExecutionData.Status cancelFarmExecution(int id, AuthenticatedUser user, UUID change) {
        return execution.cancel(id, user, change);
    }
    @Transactional
    public FarmExecutionData.Pairing pairFarmNode(int id, AuthenticatedUser user) {
        requireOwnedFarm(user, id);
        var overview = getFarmsOverview(user);
        var target = overview.farms().stream().filter(f -> f.id().equals(id)).findFirst().orElseThrow();
        Set<String> routes = executionRoutes(user, target, overview.resourceCatalog());
        for (var other : overview.farms()) {
            if (other.id() != id && !java.util.Collections.disjoint(routes,executionRoutes(user,other,overview.resourceCatalog())))
                throw new DomainException("conflict","Две фермы используют одну плату или координатор. Разделите их перед передачей управления");
        }
        return execution.pair(id,user,routes);
    }
    public FarmExecutionData.Code createFarmCode(int id,AuthenticatedUser user) { return execution.pairingCode(pairFarmNode(id,user)); }
    public FarmExecutionData.Pairing redeemFarmCode(String code) { return execution.redeem(code); }
    public FarmExecutionData.Status connectFarmCode(int id,AuthenticatedUser user,String code) {
        var f=execution.ownedRecord(id,user);
        if (!execution.localEnabled() || !execution.updatesOnline() || !"unassigned".equals(f.authority) ||
                code==null || !code.startsWith(id+"-")) throw new DomainException("conflict","Проверьте ферму и разрешите подключение к облаку");
        return execution.importPairing(id,user,pairingGateway.redeem(code));
    }
    public com.fasterxml.jackson.databind.node.ObjectNode importLocalFarm(AuthenticatedUser user,String code) {
        if (!execution.observeOnly() || !execution.localEnabled() || user==null || !user.isAdmin() || roomRepository.count()!=0)
            throw new DomainException("conflict","Импорт доступен владельцу пустой локальной установки");
        return farmTransfer.request(pairingGateway.redeem(code),"observation");
    }
    public com.fasterxml.jackson.databind.node.ObjectNode transferStatus(AuthenticatedUser user) {
        if (!execution.localEnabled() || user==null || !user.isAdmin()) throw new DomainException("forbidden","Требуется локальный владелец");
        return farmTransfer.status();
    }
    public com.fasterxml.jackson.databind.node.ObjectNode prepareOfflineFarm(AuthenticatedUser user) {
        transferStatus(user);
        if (roomRepository.count()!=0 || !execution.observeOnly()) throw new DomainException("conflict","Этот сервер уже настроен");
        return farmTransfer.request(null,"standalone");
    }
    public com.fasterxml.jackson.databind.node.ObjectNode startLocalHandover(int id,AuthenticatedUser user) {
        transferStatus(user);
        var f=execution.ownedRecord(id,user);
        if (f.nodeToken==null || !"unassigned".equals(f.authority)) throw new DomainException("conflict","Сначала подключите ферму к облачному аккаунту");
        return farmTransfer.request(new FarmExecutionData.Pairing(id,f.generation,f.nodeToken),"handover");
    }
    public FarmExecutionData.Snapshot transferSnapshot(int id,String token,UUID generation,String kind) {
        var f=execution.transferAccess(id,token,generation);
        if (!("observation".equals(kind) && "cloud".equals(f.authority)) && !("handover".equals(kind) && "fenced".equals(f.authority)))
            throw new DomainException("conflict","Режим фермы уже изменился");
        var file=farmTransfer.snapshot(requireRoom(id).getUserId(),id,generation,f.revision,kind);
        if ("handover".equals(kind)) f.checkpoint=file.checksum();
        return file;
    }
    public FarmExecutionData.Status beginNodeTransfer(int id,String token,UUID generation) {
        var f=execution.transferAccess(id,token,generation);
        var user=new AuthenticatedUser(requireRoom(id).getUserId(),"user");
        return "fenced".equals(f.authority) ? execution.status(id,user) : freezeFarm(id,user);
    }
    public FarmExecutionData.Status abortFarmHandover(int id,AuthenticatedUser owner) {
        var f=execution.ownedRecord(id,owner);
        if (execution.localEnabled() || !"fenced".equals(f.authority)) throw new DomainException("conflict","Передача уже изменилась");
        var overview=getFarmsOverview(owner);
        for (var board:overview.resourceCatalog().nativeDevices()) {
            if (!execution.targetBelongs(id,"gh/dev/"+board.deviceId())) continue;
            var state=deviceFacade.getShadowState(board.deviceId());
            if (!Boolean.TRUE.equals(board.isOnline()) || state==null || !"cloud".equals(state.brokerRoute()) ||
                    !"cloud".equals(state.brokerMode()) || state.pump()==null || !"off".equalsIgnoreCase(state.pump().status()))
                throw new DomainException("conflict","Верните Grovika в облако со страницы платы и дождитесь свежего состояния");
        }
        var previousGeneration=f.generation;
        var status=execution.abortHandover(id,owner);
        farmTransfer.forget(id,previousGeneration);
        return status;
    }
    public void enrollNodeDevice(int id,String token,UUID generation,ru.growerhub.backend.device.contract.DeviceBrokerProfile profile) {
        var f=execution.transferAccess(id,token,generation);
        if (!"fenced".equals(f.authority) || profile==null || !"reliability".equals(profile.mode()) ||
                !execution.targetBelongs(id,"gh/dev/"+profile.deviceId())) throw new DomainException("forbidden","Плата не принадлежит передаваемой ферме");
        deviceFacade.enrollLocalBroker(profile.deviceId(),new AuthenticatedUser(requireRoom(id).getUserId(),"user"),profile);
    }
    private Set<String> executionRoutes(AuthenticatedUser user, AutomationData.UserFarm farm, AutomationData.ResourceCatalog catalog) {
        var slots = java.util.stream.Stream.concat(farm.slots().stream(),farm.greenhouses().stream().flatMap(g -> g.slots().stream())).toList();
        var routes = new HashSet<String>();
        for (var coordinator : slots.stream().map(AutomationData.ResourceBinding::zigbeeCoordinatorId).filter(Objects::nonNull).distinct().toList()) {
            var source = zigbeeFacade.getCoordinator(user,coordinator);
            if (!"ZIGBEE2MQTT".equalsIgnoreCase(source.transport())) throw new DomainException("conflict","Этому координатору требуется облачное подключение");
            routes.add(source.baseTopic());
        }
        routes.addAll(nativeRoutes(farm, catalog));
        return routes;
    }
    private Set<String> nativeRoutes(AutomationData.UserFarm farm, AutomationData.ResourceCatalog catalog) {
        var slots = java.util.stream.Stream.concat(farm.slots().stream(), farm.greenhouses().stream().flatMap(g -> g.slots().stream())).toList();
        var routes = new HashSet<String>();
        var sensors = slots.stream().map(AutomationData.ResourceBinding::nativeSensorId).filter(Objects::nonNull).collect(Collectors.toSet());
        var pumps = slots.stream().map(AutomationData.ResourceBinding::nativePumpId).filter(Objects::nonNull).collect(Collectors.toSet());
        for (var device : catalog.nativeDevices())
            if (device.sensors().stream().anyMatch(s -> sensors.contains(s.id())) || device.pumps().stream().anyMatch(p -> pumps.contains(p.id())))
                routes.add("gh/dev/" + device.deviceId());
        return routes;
    }
    @Transactional
    public FarmExecutionData.Receipt receiveFarmReport(int id, String token, FarmExecutionData.Report report) {
        var proposed = report == null ? null : report.commissionedBoards();
        if (proposed != null && !proposed.isEmpty()) {
            execution.verifyCommissioningOrigin(id, token, report.generation());
            lockControlOwner(requireRoom(id).getUserId());
        }
        var receipt = execution.exchange(id, token, report);
        if (!"local".equals(receipt.authority()) || !"reliability".equals(receipt.mode()) ||
                !"reliability".equals(report.mode()) || receipt.revision() != report.revision() ||
                proposed == null || proposed.isEmpty()) return receipt;
        if (proposed.size() > 64 || proposed.stream().anyMatch(d -> d == null || !d.matches("GROVIKA_[A-F0-9]{6}")))
            throw new DomainException("conflict", "Проверьте список плат фермы");
        var owner = new AuthenticatedUser(requireRoom(id).getUserId(), "user");
        var overview = getFarmsOverview(owner);
        var allowed = overview.resourceCatalog().nativeDevices().stream().map(AutomationData.NativeDevice::deviceId)
                .filter(proposed::contains).collect(Collectors.toSet());
        for (var other : overview.farms()) {
            if (other.id() != id)
                allowed.removeAll(nativeRoutes(other, overview.resourceCatalog()).stream()
                        .map(t -> t.substring("gh/dev/".length())).toList());
        }
        var registered = execution.registerCloudBoards(id, allowed);
        return new FarmExecutionData.Receipt(receipt.generation(), receipt.authority(), receipt.mode(),
                receipt.revision(), receipt.receivedAt(), receipt.pending(), registered);
    }
    @Transactional
    public FarmExecutionData.Status importFarmPairing(int id, AuthenticatedUser user, FarmExecutionData.Pairing pairing) {
        return execution.importPairing(id,user,pairing);
    }
    @Transactional
    public FarmExecutionData.Status freezeFarm(int id, AuthenticatedUser user) {
        requireOwnedFarm(user,id);
        lockControlOwner(user.id());
        var overview=getFarmsOverview(user);
        var farm=overview.farms().stream().filter(f -> f.id()==id).findFirst().orElseThrow();
        var routes=executionRoutes(user,farm,overview.resourceCatalog());
        var slots=java.util.stream.Stream.concat(farm.slots().stream(),farm.greenhouses().stream().flatMap(g->g.slots().stream()))
                .map(AutomationData.ResourceBinding::id).collect(Collectors.toSet());
        if (controls.awaitingHardware(user,slots) || rules.dispatchInProgress(user,id,
                farm.greenhouses().stream().map(AutomationData.Greenhouse::id).collect(Collectors.toSet())))
            throw new DomainException("conflict","Дождитесь подтверждения текущих команд фермы");
        for (var other : overview.farms()) {
            if (other.id()!=id && !Collections.disjoint(routes,executionRoutes(user,other,overview.resourceCatalog())))
                throw new DomainException("conflict","У соседней фермы появились общие каналы управления");
        }
        for (var d : overview.resourceCatalog().nativeDevices()) {
            if (!routes.contains("gh/dev/"+d.deviceId())) continue;
            var state=deviceFacade.getShadowState(d.deviceId());
            if (!Boolean.TRUE.equals(d.isOnline()) || state==null || state.pump()==null ||
                    !"off".equalsIgnoreCase(state.pump().status()) || state.brokerMode()==null)
                throw new DomainException("conflict","Нужны свежие данные об остановке насоса и прошивка Grovika с локальным режимом");
        }
        if (pumpFacade.listActiveSessionProbes().stream().anyMatch(p -> Objects.equals(p.ownerId(),user.id()) || routes.contains("gh/dev/"+p.deviceKey())))
            throw new DomainException("conflict","Дождитесь завершения полива");
        return execution.freeze(id,user,routes);
    }
    @Transactional
    public FarmExecutionData.Status sealFarm(int id, AuthenticatedUser user, FarmExecutionData.Transition receipt) {
        return execution.seal(id,user,receipt);
    }
    @Transactional
    public FarmExecutionData.Receipt grantFarm(int id, String token, FarmExecutionData.Transition receipt) {
        var granted=execution.grant(id,token,receipt);
        farmTransfer.forget(id,granted.generation());
        return granted;
    }
    public boolean readyForGrant(FarmExecutionData.NodeWork node) {
        if (execution.observeOnly()) return false;
        var owner=new AuthenticatedUser(requireRoom(node.farmId()).getUserId(),"user");
        var overview=getFarmsOverview(owner);
        for (var board:overview.resourceCatalog().nativeDevices()) {
            if (!execution.targetBelongs(node.farmId(),"gh/dev/"+board.deviceId())) continue;
            var state=deviceFacade.getShadowState(board.deviceId());
            if (!Boolean.TRUE.equals(board.isOnline()) || state==null || !"local".equals(state.brokerRoute()) ||
                    !"reliability".equals(state.brokerMode()) || state.pump()==null || !"off".equalsIgnoreCase(state.pump().status())) return false;
        }
        lockControlOwner(owner.id());
        var farm=execution.ownedRecord(node.farmId(),owner);
        if (!node.generation().equals(farm.generation) || !Objects.equals(node.checkpoint(),farm.checkpoint)) return false;
        if (farm.settingsBase==null) farmConfiguration.outgoing(farm,owner);
        return true;
    }
    @Transactional
    public FarmExecutionData.StandbyReceipt standby(int id,String token,FarmExecutionData.StandbyRequest request) {
        return execution.standby(id,token,request);
    }
    @Transactional
    public FarmExecutionData.Receipt claimRemoteChange(int id,String token,FarmExecutionData.Transition change) {
        return execution.claimRemote(id,token,change);
    }
    @Transactional(readOnly=true)
    public List<FarmExecutionData.NodeWork> localNodes() { return execution.localNodes(); }
    @Transactional
    public void receiveFarmReceipt(FarmExecutionData.NodeWork node,FarmExecutionData.Receipt receipt) {
        execution.received(node,receipt);
        if ("unassigned".equals(node.authority()) && node.checkpoint()!=null && "local".equals(receipt.authority()))
            localFarmSettings(node);
    }
    public FarmExecutionData.LoginNode homeLoginNode() {
        if (!execution.updatesOnline()) return null;
        for (var node : execution.localNodes().stream().sorted(java.util.Comparator.comparingInt(FarmExecutionData.NodeWork::farmId)).toList()) {
            if (node.token() == null || !"local".equals(node.authority()) || !"reliability".equals(node.mode())) continue;
            if (!execution.recentContact(execution.settingsLocal(node.farmId(),node.generation()))) continue;
            return new FarmExecutionData.LoginNode(node,requireRoom(node.farmId()).getUserId());
        }
        return null;
    }

    public Integer verifyHomeLoginLink(int farm,String token,UUID generation) {
        execution.settingsCloud(farm,token,generation);
        return requireRoom(farm).getUserId();
    }

    public String verifyHomeLoginOwner(int farm,UUID generation,AuthenticatedUser owner) {
        if (execution.localEnabled() || owner == null || owner.isDemo()) throw new DomainException("forbidden","Требуется аккаунт владельца");
        var entry = execution.ownedRecord(farm,owner);
        if (!entry.generation.equals(generation) || !"local".equals(entry.authority) || !"reliability".equals(entry.mode))
            throw new DomainException("conflict","Облачный вход для этой фермы сейчас выключен");
        return requireRoom(farm).getName();
    }

    public FarmExecutionData.SettingsExchange localFarmSettings(FarmExecutionData.NodeWork node) { return localFarmSettings(node,false); }
    public FarmExecutionData.SettingsExchange localFarmSettings(FarmExecutionData.NodeWork node,boolean extended) {
        var owner=new AuthenticatedUser(requireRoom(node.farmId()).getUserId(),"user");
        lockControlOwner(owner.id());
        return farmConfiguration.outgoing(execution.configurationHome(node),owner,extended);
    }
    public FarmExecutionData.SettingsReceipt exchangeFarmSettings(int id,String token,FarmExecutionData.SettingsExchange payload) {
        if (payload==null) throw new DomainException("bad_request","Проверьте настройки фермы");
        var owner=new AuthenticatedUser(requireRoom(id).getUserId(),"user");
        lockControlOwner(owner.id());
        return farmConfiguration.accept(execution.configurationCloud(id,token,payload.generation()),owner,payload);
    }
    public boolean receiveFarmSettings(FarmExecutionData.NodeWork node,FarmExecutionData.SettingsExchange sent,FarmExecutionData.SettingsReceipt receipt) {
        var owner=new AuthenticatedUser(requireRoom(node.farmId()).getUserId(),"user");
        lockControlOwner(owner.id());
        var farm=execution.configurationHome(node);
        boolean accepted=farmConfiguration.received(farm,owner,sent,receipt);
        if (accepted) farm.standbySync=clock.instant();
        return accepted;
    }

    public List<FarmExecutionData.PairingCoordinator> pairingCoordinators(AuthenticatedUser user) {
        return zigbeeFacade.listCoordinators(user).stream()
                .map(c -> new FarmExecutionData.PairingCoordinator(c, homePairing(c))).toList();
    }

    private ZigbeePairing homePairing(ZigbeeCoordinatorSummary coordinator) {
        var farm = execution.homeRoute(coordinator.baseTopic());
        return farm == null ? null : pairing.status(farm, coordinator.id(), execution.recentContact(farm));
    }

    public ZigbeePairing coordinatorPairing(AuthenticatedUser owner, UUID id) {
        var coordinator = zigbeeFacade.getCoordinator(owner, id);
        var home = homePairing(coordinator);
        return home != null ? home : zigbeeFacade.farmPairing(coordinator.baseTopic(), owner.id());
    }

    public ZigbeeCommandPublishResult requestCoordinatorJoin(AuthenticatedUser user, UUID id, Integer seconds) {
        var c = zigbeeFacade.getCoordinator(user, id);
        var home = execution.homeRoute(c.baseTopic());
        if (home == null) return zigbeeFacade.permitJoin(user, id, seconds);
        var farm = execution.ownedRecord(home.farmId, user);
        execution.sharedTarget(farm.farmId, c.baseTopic());
        pairing.request(farm, id, zigbeeFacade.pairingSeconds(seconds), execution.recentContact(farm));
        return new ZigbeeCommandPublishResult("Waiting for the home coordinator", null);
    }

    public void applyCoordinatorJoin(FarmExecutionData.NodeWork node, FarmExecutionData.JoinWindow window, long deadlineNanos) {
        var farm = execution.settingsLocal(node.farmId(), node.generation());
        if (farm.revision != node.revision() || execution.localPolicy(farm.farmId) != null) return;
        var owner = new AuthenticatedUser(requireRoom(farm.farmId).getUserId(),"user");
        var c = zigbeeFacade.getCoordinator(owner, window.coordinator());
        execution.sharedTarget(farm.farmId, c.baseTopic());
        var bridge = zigbeeFacade.farmPairing(c.baseTopic(), owner.id());
        if (bridge != null && "online".equals(bridge.state()) && System.nanoTime() - deadlineNanos < 0)
            zigbeeFacade.permitJoin(owner, c.id(), window.seconds());
    }

    public List<Map<String,Object>> localCoordinatorInventory(FarmExecutionData.NodeWork node, FarmExecutionData.InventoryRequest request) {
        var farm = execution.settingsLocal(node.farmId(), node.generation());
        if (farm.revision != node.revision()) throw new DomainException("conflict","Режим фермы изменился");
        var owner = new AuthenticatedUser(requireRoom(farm.farmId).getUserId(),"user");
        var c = zigbeeFacade.getCoordinator(owner, request.coordinator());
        execution.sharedTarget(farm.farmId, c.baseTopic());
        return zigbeeFacade.farmInventory(owner, c.id(), request.hash());
    }

    public boolean acceptCoordinatorInventory(int id,String link,FarmExecutionData.InventoryPage page) {
        if (page == null || page.inventory() == null || page.inventory().hash() == null ||
                !page.inventory().hash().matches("[a-f0-9]{64}") || page.devices() == null || page.devices().size() > 32)
            throw new DomainException("bad_request","Некорректный список устройств координатора");
        var farm = execution.settingsCloud(id,link,page.generation());
        if (farm.revision != page.revision()) throw new DomainException("conflict","Режим фермы изменился");
        var owner = new AuthenticatedUser(requireRoom(id).getUserId(),"user");
        var c = zigbeeFacade.getCoordinator(owner, page.inventory().coordinator());
        var target = execution.sharedTarget(id, c.baseTopic());
        if (!Objects.equals(pairing.status(farm, c.id(), true).inventoryHash(), page.inventory().hash()))
            throw new DomainException("conflict","Список устройств координатора изменился");
        zigbeeFacade.importFarmDevices(owner, c.id(), page.devices(), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        if (page.last()) target.inventoryHash = page.inventory().hash();
        return true;
    }

    public FarmExecutionData.Activity localFarmActivity(FarmExecutionData.NodeWork node,FarmExecutionData.ActivityReceipt previous) {
        var f=execution.settingsLocal(node.farmId(),node.generation());
        var keys=execution.exchangeZones(f,node.revision());
        var owner=new AuthenticatedUser(requireRoom(f.farmId).getUserId(),"user");
        var farm=getFarmsOverview(owner).farms().stream().filter(it->it.id().equals(f.farmId)).findFirst().orElseThrow();
        return activity.snapshot(f,keys,owner,farm,previous);
    }

    public FarmExecutionData.ActivityReceipt receiveFarmActivity(int id,String link,FarmExecutionData.Activity report) {
        var f=execution.settingsCloud(id,link,report.generation());
        var keys=execution.exchangeZones(f,report.revision());
        return activity.accept(f,keys,new AuthenticatedUser(requireRoom(id).getUserId(),"user"),report);
    }

    private WateringExchange.Scope wateringScope(FarmExecutionEntity farm,long revision) {
        var s=execution.wateringScope(farm,revision);
        var placed=boxPlantRepository.findAllByBox_IdIn(List.copyOf(s.zones().keySet())).stream()
                .map(AutomationBoxPlantEntity::getPlantId).collect(Collectors.toSet());
        return new WateringExchange.Scope(s.farmId(),s.ownerId(),s.generation(),s.routes(),s.zones(),placed);
    }

    public WateringExchange.Page localWateringHistory(FarmExecutionData.NodeWork node,WateringExchange.Page previous) {
        var f=execution.settingsLocal(node.farmId(),node.generation());
        var scope=wateringScope(f,node.revision());
        var accepted=previous!=null && f.generation.equals(previous.generation()) &&
                f.revision==previous.revision() && f.standbyEpoch==previous.epoch() ? previous.receipt() : WateringExchange.Receipt.EMPTY;
        return pumpFacade.wateringPage(scope,f.revision,f.standbyEpoch,true,accepted);
    }

    public WateringExchange.Page exchangeWateringHistory(int id,String link,WateringExchange.Page page) {
        var f=execution.settingsCloud(id,link,page.generation());
        var scope=wateringScope(f,page.revision());
        if (f.standbyEpoch!=page.epoch()) throw new DomainException("conflict","Поколение исполнителя изменилось");
        var accepted=pumpFacade.receiveWateringPage(scope,page);
        var reply=pumpFacade.wateringPage(scope,f.revision,f.standbyEpoch,false,accepted);
        execution.rememberWatering(f,page);
        return reply;
    }

    public WateringExchange.Page receiveWateringHistory(FarmExecutionData.NodeWork node,WateringExchange.Page reply) {
        var f=execution.settingsLocal(node.farmId(),node.generation());
        var scope=wateringScope(f,node.revision());
        if (f.revision!=reply.revision() || f.standbyEpoch!=reply.epoch())
            throw new DomainException("conflict","Поколение исполнителя изменилось");
        var accepted=pumpFacade.receiveWateringPage(scope,reply);
        return new WateringExchange.Page(f.generation,f.revision,f.standbyEpoch,List.of(),List.of(),accepted.sessions(),List.of(),accepted.direct());
    }

    public FarmExecutionData.Observations localFarmReadings(FarmExecutionData.NodeWork node) {
        var farm = execution.settingsLocal(node.farmId(),node.generation());
        var owner = requireRoom(node.farmId()).getUserId();
        var peers = new ArrayList<ZigbeePairing>();
        var readings = new java.util.TreeMap<String,ru.growerhub.backend.common.contract.FarmReading>();
        for (String route : execution.registeredRoutes(node.farmId())) {
            if (route.startsWith("gh/dev/")) {
                var reading = deviceFacade.farmReading(route.substring("gh/dev/".length()), owner);
                if (reading != null) readings.put(reading.key(), reading);
            } else {
                var peer = zigbeeFacade.farmPairing(route, owner);
                if (peer != null) peers.add(peer);
                for (var reading : zigbeeFacade.farmReadings(route, owner)) readings.put(reading.key(), reading);
            }
        }
        var ordered = farm.readingCursor == null ? readings : readings.tailMap(farm.readingCursor, false);
        var page = (ordered.isEmpty() ? readings : ordered).values().stream().limit(readingBatchSize).toList();
        return new FarmExecutionData.Observations(farm.generation,page,farm.revision,peers);
    }

    public FarmExecutionData.ObservationReceipt acceptFarmReadings(int id,String token,FarmExecutionData.Observations payload) {
        if (payload == null || payload.readings() == null || payload.readings().size() > readingBatchSize)
            throw new DomainException("bad_request","Некорректная порция показаний");
        var farm = execution.settingsCloud(id,token,payload.generation());
        var owner = requireRoom(id).getUserId();
        if (execution.leased(farm)) return new FarmExecutionData.ObservationReceipt(farm.generation,
                homeAuth.farmOwner(owner,farm.generation), farm.revision, List.of(), List.of());
        var routes = execution.registeredRoutes(id);
        var latest = LocalDateTime.ofInstant(clock.instant().plus(readingClockTolerance), ZoneOffset.UTC);
        for (var reading : payload.readings()) {
            if (reading == null || reading.route() == null || !routes.contains(reading.route()) || reading.state() == null
                    || !reading.state().isObject() || reading.observedAt() == null || reading.observedAt().isAfter(latest)) continue;
            if (reading.route().startsWith("gh/dev/") && reading.ieee() == null)
                deviceFacade.receiveFarmReading(reading.route().substring("gh/dev/".length()), owner, reading);
            else if (reading.ieee() != null) zigbeeFacade.receiveFarmReading(owner, reading);
        }
        var windows = new ArrayList<FarmExecutionData.JoinWindow>();
        var inventories = new ArrayList<FarmExecutionData.InventoryRequest>();
        if (Objects.equals(payload.revision(), farm.revision) && payload.coordinators() != null && !payload.coordinators().isEmpty()) {
            var coords = zigbeeFacade.farmCoordinatorRoutes(owner, routes);
            var seen = new HashSet<UUID>();
            for (var peer : payload.coordinators()) {
                if (peer == null || !coords.containsKey(peer.coordinator()) || !seen.add(peer.coordinator())
                        || !("online".equals(peer.state()) || "offline".equals(peer.state()))) continue;
                var delivery = pairing.observe(farm, peer);
                if (delivery != null) windows.add(delivery);
                var target = execution.sharedTarget(id, coords.get(peer.coordinator()));
                if (peer.inventoryHash() != null && peer.inventoryHash().matches("[0-9a-f]{64}")
                        && !peer.inventoryHash().equals(target.inventoryHash))
                    inventories.add(new FarmExecutionData.InventoryRequest(peer.coordinator(), peer.inventoryHash()));
            }
        }
        return new FarmExecutionData.ObservationReceipt(farm.generation, homeAuth.farmOwner(owner,farm.generation),
                farm.revision, windows, inventories);
    }

    public void confirmFarmReadings(FarmExecutionData.NodeWork node,FarmExecutionData.Observations sent,FarmExecutionData.ObservationReceipt receipt) {
        var owner = requireRoom(node.farmId()).getUserId();
        lockControlOwner(owner);
        var farm = execution.settingsLocal(node.farmId(),node.generation());
        if (receipt == null || !farm.generation.equals(receipt.generation()) || receipt.owner() == null) return;
        homeAuth.receiveFarmOwner(owner,receipt.owner());
        if (!sent.readings().isEmpty()) farm.readingCursor = sent.readings().getLast().key();
    }

    public com.fasterxml.jackson.databind.node.ObjectNode farmConflicts(int id,AuthenticatedUser owner) {
        return farmConfiguration.conflicts(execution.ownedRecord(id,owner));
    }
    public com.fasterxml.jackson.databind.node.ObjectNode resolveFarmConflict(int id,AuthenticatedUser owner,FarmExecutionData.Resolution request) {
        lockControlOwner(owner.id());
        return farmConfiguration.resolve(execution.ownedRecord(id,owner),owner,request,execution.localEnabled());
    }
    @Transactional
    public void acceptFarmChange(FarmExecutionData.NodeWork node,FarmExecutionData.Change change) { execution.acceptRemote(node,change); }
    @Transactional
    public boolean takeAutonomyReceipt(FarmExecutionData.NodeWork node) { return execution.takeAutonomyReceipt(node); }
    @Transactional
    public FarmExecutionData.Policy localFarmPolicy(int farmId) { return execution.localPolicy(farmId); }
    @Transactional(readOnly = true)
    public List<String> localCommissionedBoards(FarmExecutionData.NodeWork node) {
        return "local".equals(node.authority()) && "reliability".equals(node.mode())
                ? execution.localOnlyBoards(node.farmId()) : List.of();
    }
    public void confirmCloudBoard(FarmExecutionData.NodeWork node, String device) {
        execution.confirmRegisteredBoard(node, device);
    }
    @Transactional
    public void confirmFarmPolicy(int farmId,FarmExecutionData.Policy policy) { execution.confirmed(farmId,policy); }
    @Transactional
    public FarmExecutionData.HandoffReceipt coordinateFarmHandoff(int id,String token,FarmExecutionData.HandoffRequest request) {
        var owner=lockHandoffOwner(id);
        var f=execution.handoffAccess(id,token,request);
        var change=execution.handoffChange(f,request);
        if (execution.handoffAlreadyFinished(f,change))
            return new FarmExecutionData.HandoffReceipt(execution.handoffReceipt(f),null);
        boolean toCloud="cloud".equals(change.mode);
        var routes=execution.registeredRoutes(id);
        var farm=handoffFarm(id,owner,routes);
        var boards=handoffBoards(routes);
        ObjectNode runtime=null;
        switch (Objects.toString(request.step(),"")) {
            case "claim" -> {
                if (!toCloud && f.handoffId==null) requireQuietFarm(farm,owner,routes,boards,"cloud",f.revision);
                execution.claimHandoff(f,change);
                if (!toCloud) runtime=execution.readRuntime(id);
            }
            case "route" -> {
                execution.requireHandoff(f,change);
                if (toCloud) throw new DomainException("conflict","Ожидаем домашнее подтверждение");
                sendHandoffPolicies(boards,owner,"cloud","reliability",f.revision+1,change.id);
            }
            case "finish" -> {
                execution.requireHandoff(f,change);
                if (!farmConfiguration.agreedForHandoff(f,owner))
                    throw new DomainException("conflict","Ожидаем сверку настроек фермы");
                if (toCloud) {
                    requireHandoffTargets(owner,routes,boards,"cloud",f.revision+1,f.handoffAt);
                    execution.applyRuntime(id,request.runtime());
                }
                return new FarmExecutionData.HandoffReceipt(execution.completeHandoff(f,change),null);
            }
            default -> throw new DomainException("bad_request","Проверьте этап передачи управления");
        }
        return new FarmExecutionData.HandoffReceipt(execution.handoffReceipt(f),runtime);
    }

    public boolean managedHandoffSupported() { return execution.managedHandoffSupported(); }

    @Transactional
    public FarmExecutionData.HandoffWork beginHomeHandoff(FarmExecutionData.NodeWork node,FarmExecutionData.Change change) {
        var owner=lockHandoffOwner(node.farmId());
        var f=execution.lockHomeHandoff(node);
        if (f.handoffId==null) {
            var routes=execution.registeredRoutes(f.farmId);
            var farm=handoffFarm(f.farmId,owner,routes);
            if ("cloud".equals(change.mode())) {
                requireQuietFarm(farm,owner,routes,handoffBoards(routes),"local",f.revision);
                execution.readRuntime(f.farmId);
            }
        }
        execution.beginHomeHandoff(f,change);
        return execution.homeHandoffWork(f,change);
    }

    @Transactional
    public FarmExecutionData.HandoffWork prepareHomeHandoff(FarmExecutionData.NodeWork node,FarmExecutionData.Change change,ObjectNode runtime) {
        var owner=lockHandoffOwner(node.farmId());
        var f=execution.lockHomeHandoff(node);
        if (!farmConfiguration.agreedForHandoff(f,owner))
            throw new DomainException("conflict","Ожидаем сверку настроек фермы");
        execution.setHomeHandoffRoute(f,change,runtime);
        return execution.homeHandoffWork(f,change);
    }

    @Transactional
    public ObjectNode verifyHomeHandoff(FarmExecutionData.NodeWork node,FarmExecutionData.Change change) {
        var owner=lockHandoffOwner(node.farmId());
        var f=execution.lockHomeHandoff(node);
        var work=execution.homeHandoffWork(f,change);
        if (!farmConfiguration.agreedForHandoff(f,owner))
            throw new DomainException("conflict","Ожидаем сверку настроек фермы");
        var routes=execution.registeredRoutes(node.farmId());
        handoffFarm(node.farmId(),owner,routes);
        if ("cloud".equals(work.route())) {
            sendHandoffPolicies(work.boards(),owner,"local","cloud",node.revision()+1,change.id());
            return execution.readRuntime(node.farmId());
        }
        if (!"local".equals(work.route())) throw new DomainException("conflict","Ожидаем службу координатора");
        requireHandoffTargets(owner,routes,work.boards(),"local",node.revision()+1,work.since());
        return null;
    }

    @Transactional
    public void confirmHomeHandoff(FarmExecutionData.NodeWork node,FarmExecutionData.Change change,FarmExecutionData.Receipt receipt) {
        execution.confirmHomeHandoff(node,change,receipt);
    }

    @Transactional
    public void retireHomeLink(FarmExecutionData.NodeWork node) { execution.retireHomeLink(node); }

    private AuthenticatedUser lockHandoffOwner(int id) {
        var owner=new AuthenticatedUser(requireRoom(id).getUserId(),"user");
        lockControlOwner(owner.id());
        return owner;
    }

    private AutomationData.UserFarm handoffFarm(int id,AuthenticatedUser owner,Set<String> routes) {
        var overview=getFarmsOverview(owner);
        var farm=overview.farms().stream().filter(f->f.id()==id).findFirst().orElseThrow();
        if (!routes.containsAll(executionRoutes(owner,farm,overview.resourceCatalog())))
            throw new DomainException("conflict","Сначала подключите все назначенные устройства к обоим исполнителям");
        return farm;
    }

    private List<String> handoffBoards(Set<String> routes) {
        return routes.stream().filter(t -> t.startsWith("gh/dev/")).map(t -> t.substring(7)).toList();
    }

    private void requireQuietFarm(AutomationData.UserFarm farm,AuthenticatedUser owner,Set<String> routes,List<String> boards,String route,long revision) {
        var slots=java.util.stream.Stream.concat(farm.slots().stream(),farm.greenhouses().stream().flatMap(g -> g.slots().stream()))
                .map(AutomationData.ResourceBinding::id).collect(Collectors.toSet());
        var zones=farm.greenhouses().stream().map(AutomationData.Greenhouse::id).collect(Collectors.toSet());
        if (controls.awaitingHardware(owner,slots) || rules.dispatchInProgress(owner,farm.id(),zones))
            throw new DomainException("conflict","Дождитесь подтверждения текущих команд фермы");
        if (pumpFacade.listActiveSessionProbes().stream().filter(p -> Objects.equals(p.ownerId(),owner.id())).anyMatch(p ->
                routes.contains(p.zigbeeTarget()==null ? "gh/dev/"+p.deviceKey() : zigbeeFacade.wateringRoute(p.zigbeeTarget().coordinatorId()))))
            throw new DomainException("conflict","Дождитесь завершения полива");
        if (boards.stream().anyMatch(board -> !readyHandoffBoard(board,route,revision,null)))
            throw new DomainException("conflict","Нужны обновлённая Grovika и свежее сообщение об остановке насоса");
    }

    private boolean readyHandoffBoard(String board,String route,long revision,Instant after) {
        var state=deviceFacade.directPumpReport(board);
        var fw=deviceFacade.getFirmwareStatus(board);
        return fw!=null && fw.online() && state!=null && Boolean.TRUE.equals(state.brokerHandoff()) &&
                route.equals(state.route()) && Long.valueOf(revision).equals(state.revision()) && "off".equals(state.status()) &&
                ("cloud".equals(route) ? "cloud" : "reliability").equals(state.mode()) &&
                (after==null || state.receivedAt().isAfter(LocalDateTime.ofInstant(after,ZoneOffset.UTC)));
    }

    private void sendHandoffPolicies(List<String> boards,AuthenticatedUser owner,String source,String target,long revision,UUID change) {
        for (String board : boards) {
            if (readyHandoffBoard(board,source,revision-1,null))
                deviceFacade.sendBrokerPolicy(board,owner,target,revision,change.toString().replace("-",""));
        }
    }

    private void requireHandoffTargets(AuthenticatedUser owner,Set<String> routes,List<String> boards,String route,long revision,Instant after) {
        if (boards.stream().anyMatch(board -> !readyHandoffBoard(board,route,revision,after)))
            throw new DomainException("conflict","Ожидаем подключение Grovika и подтверждение остановки насоса");
        var since=LocalDateTime.ofInstant(after,ZoneOffset.UTC);
        for (var c : zigbeeFacade.listCoordinators(owner))
            if (routes.contains(c.baseTopic()) && !zigbeeFacade.confirmedLiveCoordinator(owner,c.id(),since))
                throw new DomainException("conflict","Ожидаем живые сообщения от Zigbee2MQTT");
    }

    @Transactional
    public FarmExecutionData.Status recoverFarm(int id,AuthenticatedUser user,FarmExecutionData.Recovery request) {
        var since=LocalDateTime.ofInstant(execution.recoveryRequested(id,user,request),ZoneOffset.UTC);
        var overview=getFarmsOverview(user);
        var farm=overview.farms().stream().filter(f->f.id()==id).findFirst().orElseThrow();
        var routes=executionRoutes(user,farm,overview.resourceCatalog());
        for (var device : overview.resourceCatalog().nativeDevices()) {
            if (!routes.contains("gh/dev/"+device.deviceId()) && !execution.targetBelongs(id,"gh/dev/"+device.deviceId())) continue;
            var s=deviceFacade.getShadowState(device.deviceId());
            if (s==null || !"cloud".equals(s.brokerMode()) || !"cloud".equals(s.brokerRoute()) || s.pump()==null ||
                    !"off".equalsIgnoreCase(s.pump().status()) || !Boolean.TRUE.equals(device.isOnline()) ||
                    device.lastSeenAt()==null || !device.lastSeenAt().isAfter(since))
                throw new DomainException("conflict","Верните Grovika в облако на странице платы и дождитесь свежего состояния остановленного насоса");
        }
        for (var coordinator : zigbeeFacade.listCoordinators(user)) {
            if (routes.contains(coordinator.baseTopic()) && !zigbeeFacade.confirmedRecoveryConnection(user,coordinator.id(),since))
                throw new DomainException("conflict","Обновите реквизиты этого координатора, подключите облачный коннектор и дождитесь свежих данных");
        }
        return execution.recover(id,user,request);
    }
    @Transactional
    public boolean needsWaterReceipt(String route) {
        return execution.requiresWaterIntent(route);
    }
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void recordWaterIntent(FarmExecutionData.WaterIntent intent) {
        execution.waterIntent(intent,objectMapper);
    }
    @Transactional
    public FarmExecutionData.WaterBoundary waterBoundary(String topic) {
        return execution.waterBoundary(topic);
    }
    @Transactional
    public void publishPumpStop(String device,Runnable publish) {
        execution.publish("gh/dev/"+device+"/cmd",()->{
            var status=deviceFacade.getFirmwareStatus(device);
            var shadow=deviceFacade.getShadowState(device);
            return status!=null && status.online() && shadow!=null && "reliability".equals(shadow.brokerMode())
                    && "cloud".equals(shadow.brokerRoute());
        },publish);
    }
    @Transactional
    public void publishFarmBrokerPolicy(String topic,String mode,long revision,String correlation,Runnable publish) {
        execution.publishHandoffPolicy(topic,mode,revision,correlation,publish);
    }

    @Transactional
    public void publishForExecutor(String topic, Runnable publish) {
        execution.publish(topic,publish);
    }
    @Transactional
    public void publishFarmEnrollment(String topic,Runnable send) { execution.enroll(topic,send); }

    @Transactional(readOnly = true)
    public List<ControlData.Status> listControls(AuthenticatedUser user) {
        var all=controls.list(user);
        if (all.isEmpty() || !execution.hasHomeExecutor(user.id())) return all;
        var slots=getFarmsOverview(user).farms().stream().flatMap(f->farmBindings(f).stream()).filter(controls::switchChannel)
                .collect(java.util.stream.Collectors.toMap(AutomationData.ResourceBinding::id,r->r));
        return all.stream().map(s->reportedControl(user,slots.get(s.resourceId()),s)).toList();
    }
    @Transactional(readOnly = true)
    public ControlData.Status getControl(Integer resourceId, AuthenticatedUser user) { return reportedControl(user,controls.resource(resourceId,user),controls.get(resourceId,user)); }
    public ControlData.Status setManualControl(Integer resourceId, ControlData.Manual request, AuthenticatedUser user) { return controls.manual(resourceId, request, user); }
    public ControlData.Status setControlPolicy(Integer resourceId, ControlData.Policy request, AuthenticatedUser user) { return controls.savePolicy(resourceId, request, user); }
    public ControlData.Status releaseManualControl(Integer resourceId, UUID demandId, int revision, AuthenticatedUser user) { return controls.releaseManual(resourceId, demandId, revision, user); }
    @Transactional(readOnly = true)
    public List<Integer> controlOwnersDue() { return controls.ownersDue(); }
    public void reconcileControls(Integer owner) { controls.reconcile(owner); }
    public ControlData.Step claimControlCommand(Integer owner) { return controls.claim(owner); }
    public void executeControlCommand(ControlData.Step step) { controls.execute(step); }
    public void finishControlCommand(ControlData.Step step, boolean success) { controls.finish(step, success); }
    public void maintainControls() { controls.maintain(); }

    private FarmExecutionData.Channel channel(AutomationData.ResourceBinding r) {
        String scope="BOX".equals(r.scopeType())?requireBox(r.scopeId()).getFarmLinkId().toString():r.scopeId().toString();
        return new FarmExecutionData.Channel(r.zigbeeCoordinatorId(),r.zigbeeIeeeAddress(),r.commandProperty(),r.scopeType(),scope,r.role());
    }

    private List<AutomationData.ResourceBinding> farmBindings(AutomationData.UserFarm f) {
        return java.util.stream.Stream.concat(f.slots().stream(),f.greenhouses().stream().flatMap(g -> g.slots().stream())).toList();
    }

    private AutomationData.ResourceBinding boundSwitch(AuthenticatedUser owner,UUID coord,String ieee,String property) {
        return getFarmsOverview(owner).farms().stream().flatMap(f -> farmBindings(f).stream())
                .filter(controls::switchChannel).filter(r -> coord.equals(r.zigbeeCoordinatorId()) &&
                        Objects.equals(ieee,r.zigbeeIeeeAddress()) && Objects.equals(property,r.commandProperty())).findFirst().orElse(null);
    }

    private FarmExecutionEntity homeFor(AuthenticatedUser owner,UUID coord) {
        if (owner==null || !execution.hasHomeExecutor(owner.id())) return null;
        var c=zigbeeFacade.getCoordinator(owner,coord);
        var farm=execution.homeRoute(c.baseTopic());
        if (farm!=null) {
            requireOwnedFarm(owner,farm.farmId);
            execution.sharedTarget(farm.farmId,c.baseTopic());
        }
        return farm;
    }

    public java.util.concurrent.CompletableFuture<ZigbeeCommandPublishResult> requestZigbeeProperty(
            AuthenticatedUser owner, UUID coord, String ieee, String property, Object value, Integer ttl, UUID id) {
        var farm=homeFor(owner,coord);
        if (farm==null) return java.util.concurrent.CompletableFuture.completedFuture(setManualZigbeeProperty(owner,coord,ieee,property,value,ttl,id));
        var address=ieee==null?null:ieee.trim().toLowerCase(Locale.ROOT);
        var prop=property==null?null:property.trim().toLowerCase(Locale.ROOT);
        var r=boundSwitch(owner,coord,address,prop);
        if (r==null) zigbeeFacade.validateHomeProperty(owner,coord,address,prop,value);
        var key=r==null ? new FarmExecutionData.Channel(coord,address,prop,null,null,null) : channel(r);
        var request=new FarmExecutionData.DeviceCommand(id==null?UUID.randomUUID():id,key,value,ttl,null,null);
        return manualCommands.submit(farm,request).thenApply(done -> new ZigbeeCommandPublishResult("Домашний сервер принял команду",null));
    }

    public java.util.concurrent.CompletableFuture<ZigbeeCommandPublishResult> requestAdminZigbeeProperty(
            AuthenticatedUser owner,String ieee,String property,Object value,Integer ttl,UUID id) {
        if (owner==null || !owner.isAdmin()) throw new DomainException("forbidden","Нужны права администратора");
        var device=zigbeeFacade.getDevicesForUser(owner).stream().filter(d -> d.device().ieeeAddress().equalsIgnoreCase(ieee)).findFirst()
                .orElseThrow(() -> new DomainException("not_found","Устройство не найдено среди ваших координаторов"));
        if (homeFor(owner,device.coordinatorId())!=null) return requestZigbeeProperty(owner,device.coordinatorId(),ieee,property,value,ttl,id);
        return java.util.concurrent.CompletableFuture.completedFuture(setLegacyManualZigbeeProperty(owner,ieee,property,value,ttl,id));
    }

    public java.util.concurrent.CompletableFuture<ControlData.Status> requestResourceControl(Integer id,ControlData.Manual request,
            UUID release,Integer revision,AuthenticatedUser owner) {
        var bound=controls.resource(id,owner);
        var farm=homeFor(owner,bound.zigbeeCoordinatorId());
        if (farm==null) return java.util.concurrent.CompletableFuture.completedFuture(release==null ?
                controls.manual(id,request,owner) : controls.releaseManual(id,release,revision,owner));
        if (release==null && (request==null || request.requestId()==null || request.value()==null))
            throw new DomainException("bad_request","Проверьте параметры ручной команды");
        var cmd=new FarmExecutionData.DeviceCommand(release==null?request.requestId():UUID.randomUUID(),channel(bound),
                release==null?request.value():null,release==null?request.ttlSeconds():null,release,revision);
        var policy=controls.get(id,owner).policy();
        return manualCommands.submit(farm,cmd).thenApply(answer -> answer.status().forBinding(id,policy));
    }

    public FarmExecutionData.DevicePoll devicePoll(FarmExecutionData.NodeWork node) {
        var f=execution.settingsLocal(node.farmId(),node.generation());
        if (f.revision!=node.revision()) throw new DomainException("conflict","Режим фермы изменился");
        var owner=new AuthenticatedUser(requireRoom(f.farmId).getUserId(),"user");
        var farm=getFarmsOverview(owner).farms().stream().filter(x->x.id().equals(f.farmId)).findFirst().orElseThrow();
        var slots=farmBindings(farm).stream().filter(controls::switchChannel)
                .collect(java.util.stream.Collectors.toMap(AutomationData.ResourceBinding::id,r->r));
        var states=controls.list(owner).stream().filter(s->slots.containsKey(s.resourceId()))
                .map(s->new FarmExecutionData.ChannelState(channel(slots.get(s.resourceId())),s)).toList();
        return new FarmExecutionData.DevicePoll(f.generation,f.revision,states);
    }

    public FarmExecutionData.DeviceBatch pollDeviceCommands(int id,String token,FarmExecutionData.DevicePoll poll) {
        var f=execution.settingsCloud(id,token,poll.generation());
        if (f.revision!=poll.revision() || poll.states()==null) throw new DomainException("conflict","Режим фермы изменился");
        var states=new java.util.HashMap<FarmExecutionData.Channel,ControlData.Status>();
        for (var state:poll.states()) if (state!=null && state.channel()!=null && state.status()!=null)
            states.put(state.channel(),state.status());
        return new FarmExecutionData.DeviceBatch(f.generation,f.revision,manualCommands.poll(f,Map.copyOf(states)));
    }

    public FarmExecutionData.DeviceAnswer applyHomeCommand(FarmExecutionData.NodeWork node,FarmExecutionData.DeviceCommand cmd,long deadline) {
        var f=execution.settingsLocal(node.farmId(),node.generation());
        if (f.revision!=node.revision() || execution.localPolicy(f.farmId)!=null)
            throw new DomainException("conflict","Режим фермы изменился");
        var owner=new AuthenticatedUser(requireRoom(f.farmId).getUserId(),"user");
        var ch=cmd.channel();
        var coord=zigbeeFacade.getCoordinator(owner,ch.coordinator());
        execution.sharedTarget(f.farmId,coord.baseTopic());
        var bound=boundSwitch(owner,coord.id(),ch.ieee(),ch.property());
        if (bound!=null && !Objects.equals("BOX".equals(bound.scopeType())?requireBox(bound.scopeId()).getRoomId():bound.scopeId(),f.farmId))
            throw new DomainException("forbidden","Канал находится в другой ферме");
        if (bound==null ? ch.role()!=null : !channel(bound).equals(ch))
            throw new DomainException("conflict","Назначение устройства изменилось. Обновите страницу");
        if (System.nanoTime()-deadline>=0) throw new DomainException("conflict","Срок команды истёк");
        if (bound!=null) {
            var status=cmd.release()!=null ? controls.releaseManual(bound.id(),cmd.release(),cmd.demandRevision(),owner)
                    : controls.manual(bound.id(),new ControlData.Manual(cmd.id(),cmd.value(),cmd.ttl()==null?controls.defaultManualTtlSeconds():cmd.ttl()),owner);
            return new FarmExecutionData.DeviceAnswer(cmd.id(),status,null);
        }
        if (cmd.release()!=null) throw new DomainException("conflict","Канал управления изменился");
        zigbeeFacade.setDeviceProperty(owner,coord.id(),ch.ieee(),ch.property(),cmd.value());
        return new FarmExecutionData.DeviceAnswer(cmd.id(),null,null);
    }

    public void confirmDeviceCommand(int id,String token,FarmExecutionData.DeviceAck ack) {
        var f=execution.settingsCloud(id,token,ack.generation());
        if (f.revision==ack.revision() && ack.answer()!=null) manualCommands.complete(f,ack.answer());
    }

    private ControlData.Status reportedControl(AuthenticatedUser owner,AutomationData.ResourceBinding slot,ControlData.Status stored) {
        var farm=homeFor(owner,slot.zigbeeCoordinatorId());
        var latest=farm==null?null:manualCommands.state(farm,channel(slot));
        return latest==null?stored:latest.forBinding(slot.id(),stored.policy());
    }

    public ru.growerhub.backend.zigbee.contract.ZigbeeCommandPublishResult setManualZigbeeProperty(
            AuthenticatedUser user, UUID coordinator, String ieee, String property, Object value, Integer ttl, UUID requestId) {
        String normalizedProperty = property == null ? null : property.trim().toLowerCase(Locale.ROOT);
        String normalizedIeee = ieee == null ? null : ieee.trim().toLowerCase(Locale.ROOT);
        var target = getFarmsOverview(user).farms().stream().flatMap(f -> java.util.stream.Stream.concat(f.slots().stream(), f.greenhouses().stream().flatMap(g -> g.slots().stream())))
                .filter(r -> Objects.equals(r.zigbeeCoordinatorId(), coordinator) && Objects.equals(r.zigbeeIeeeAddress(), normalizedIeee)
                        && Objects.equals(r.commandProperty(), normalizedProperty) && controls.switchChannel(r)).findFirst().orElse(null);
        if (target != null) {
            controls.manual(target.id(), new ControlData.Manual(requestId == null ? UUID.randomUUID() : requestId, value,
                    ttl == null ? controls.defaultManualTtlSeconds() : ttl), user);
            return new ru.growerhub.backend.zigbee.contract.ZigbeeCommandPublishResult("control request saved", null);
        }
        return zigbeeFacade.setDeviceProperty(user, coordinator, normalizedIeee, normalizedProperty, value);
    }

    public ru.growerhub.backend.zigbee.contract.ZigbeeCommandPublishResult setLegacyManualZigbeeProperty(
            AuthenticatedUser user, String ieee, String property, Object value, Integer ttl, UUID requestId) {
        if (user == null || !user.isAdmin()) throw new DomainException("forbidden", "Нужны права администратора");
        var device = zigbeeFacade.getDevicesForUser(user).stream().filter(d -> d.device().ieeeAddress().equalsIgnoreCase(ieee)).findFirst().orElse(null);
        if (device == null) throw new DomainException("not_found", "Устройство не найдено среди ваших координаторов");
        String normalizedProperty = property == null ? null : property.trim().toLowerCase(Locale.ROOT);
        boolean bound = getFarmsOverview(user).farms().stream().flatMap(f -> java.util.stream.Stream.concat(f.slots().stream(), f.greenhouses().stream().flatMap(g -> g.slots().stream())))
                .anyMatch(r -> Objects.equals(r.zigbeeCoordinatorId(), device.coordinatorId()) && Objects.equals(r.zigbeeIeeeAddress(), device.device().ieeeAddress())
                        && Objects.equals(r.commandProperty(), normalizedProperty) && controls.switchChannel(r));
        if (!bound) return zigbeeFacade.setOwnedAdminDeviceProperty(user, device.coordinatorId(), device.device().ieeeAddress(), normalizedProperty, value);
        return setManualZigbeeProperty(user, device.coordinatorId(), ieee, property, value, ttl, requestId);
    }

    @Transactional(readOnly = true)
    public List<RuleData.Rule> listRules(AuthenticatedUser user) {
        return rules.list(user).stream().map(r->displayRule(r,user)).toList();
    }
    private RuleData.Rule displayRule(RuleData.Rule r,AuthenticatedUser user) {
        var trace=activity.trace(user.id(),r);
        return trace==null ? r : new RuleData.Rule(r.id(),r.revision(),r.enabled(),r.definition(),r.description(),r.updatedAt(),trace.reason());
    }
    @Transactional(readOnly = true)
    public RuleData.Rule getRule(UUID id, AuthenticatedUser user) { return displayRule(rules.get(id,user),user); }
    @Transactional(readOnly = true)
    public RuleData.Preview previewRule(UUID id, RuleData.Definition definition, AuthenticatedUser user) { return rules.preview(id, definition, user); }
    public Map<String, Object> ruleSchema() { return rules.schema(); }
    public RuleData.Rule saveRule(UUID id, RuleData.Save command, AuthenticatedUser user) { return rules.save(id, command, user); }
    public RuleData.Rule addLinkedRule(UUID id,RuleData.Save command,AuthenticatedUser user) { return rules.addLinked(id,command,user); }
    public RuleData.Rule toggleRule(UUID id, RuleData.Toggle command, AuthenticatedUser user) { return rules.toggle(id, command, user); }
    public RuleData.Rule restoreRule(UUID id, RuleData.Restore command, AuthenticatedUser user) { return rules.restore(id, command, user); }
    @Transactional(readOnly = true)
    public List<RuleData.Version> ruleVersions(UUID id, AuthenticatedUser user) { return rules.versions(id, user); }
    @Transactional(readOnly = true)
    public List<RuleData.Run> ruleHistory(UUID id, AuthenticatedUser user) {
        var trace=activity.trace(user.id(),rules.get(id,user));
        return trace==null ? rules.history(id,user) : trace.events();
    }
    @Transactional(readOnly = true)
    public String ruleFingerprint(RuleData.Definition definition, AuthenticatedUser user) { return rules.fingerprint(definition, user); }
    @Transactional(readOnly = true)
    public String scenarioFingerprint(String scope, int id, AuthenticatedUser user) { return rules.scenarioFingerprint(scope, id, user); }
    @Transactional(readOnly = true)
    public com.fasterxml.jackson.databind.JsonNode previewDeviceCommand(com.fasterxml.jackson.databind.JsonNode command, AuthenticatedUser user) { return rules.validateCommand(command, user); }
    public com.fasterxml.jackson.databind.JsonNode applyDeviceCommand(com.fasterxml.jackson.databind.JsonNode command, AuthenticatedUser user) { return rules.command(command, user); }
    @Transactional(readOnly = true)
    public List<Integer> ruleOwnersDue() { return rules.ownersDue(); }
    public void evaluateRules(Integer owner) { rules.evaluate(owner); }
    public RuleData.Step claimRuleStep(Integer owner) { return rules.claim(owner); }
    public com.fasterxml.jackson.databind.JsonNode executeRuleStep(RuleData.Step step) { return rules.execute(step); }
    public void finishRuleStep(RuleData.Step step, com.fasterxml.jackson.databind.JsonNode result, boolean success) { rules.finish(step, result, success); }
    @Transactional(readOnly = true)
    public boolean ruleControlConditionAllowed(UUID ruleId, int revision, AuthenticatedUser user, boolean started) { return rules.controlConditionAllowed(ruleId, revision, user, started); }
    @Transactional(readOnly = true)
    public Map<Integer, Map<String, String>> controlInputWarnings(AuthenticatedUser user) { return rules.controlInputWarnings(user); }
    @Transactional(readOnly = true)
    public Map<Integer, List<ControlData.Source>> configuredControlSources(AuthenticatedUser user) { return rules.configuredControlSources(user); }

    @Transactional(readOnly = true)
    public void previewScenario(AuthenticatedUser user, String scope, Integer scopeId, AutomationData.ScenarioConfigRequest command) {
        if (AutomationData.SCOPE_ROOM.equals(scope)) requireOwnedFarm(user, scopeId); else if (AutomationData.SCOPE_BOX.equals(scope)) requireOwnedGreenhouse(user, scopeId);
        else throw new DomainException("unprocessable", "Выберите ферму или теплицу");
        var allowed = AutomationData.SCOPE_ROOM.equals(scope) ? ROOM_SCENARIOS : BOX_SCENARIOS;
        if (!allowed.contains(command.scenarioType())) throw new DomainException("unprocessable", "Сценарий недоступен для этой области");
        validateScenarioConfig(scope, scopeId, command.scenarioType(), Boolean.TRUE.equals(command.enabled()), mergeDefaults(command.scenarioType(), command.config()));
    }

    @Transactional(readOnly = true)
    public WateringPlanData.Plan getWateringPlan(AuthenticatedUser user, Integer greenhouseId) {
        var box = requireOwnedGreenhouse(user, greenhouseId);
        var config = configFor(AutomationData.SCOPE_BOX, greenhouseId, AutomationData.SCENARIO_WATERING);
        if (config == null || !wateringPlans.supports(configMap(config, AutomationData.SCENARIO_WATERING))) return null;
        return calculateWateringPlan(box, config, buildOwnedCatalog(user), nowUtc(), userFacade.getTimezone(user.id()));
    }

    @Transactional(readOnly = true)
    public AutomationData.ProductAnalyticsSnapshot getProductAnalytics() {
        Set<Integer> demoOwners = userFacade.getDemoOwnerIds();
        List<AutomationRoomEntity> rooms = roomRepository.findAll().stream().filter(room -> !demoOwners.contains(room.getUserId())).toList();
        List<AutomationBoxEntity> boxes = boxRepository.findAll().stream().filter(box -> !demoOwners.contains(box.getRoom().getUserId())).toList();
        Map<Integer, Integer> roomOwners = rooms.stream()
                .collect(Collectors.toMap(AutomationRoomEntity::getId, AutomationRoomEntity::getUserId));
        Map<Integer, Integer> boxOwners = boxes.stream()
                .collect(Collectors.toMap(AutomationBoxEntity::getId, box -> box.getRoom().getUserId()));
        Set<Integer> usersWithZone = boxes.stream()
                .map(box -> box.getRoom().getUserId())
                .collect(Collectors.toSet());
        Set<Integer> usersWithAutomation = new HashSet<>();
        long enabled = 0;

        for (AutomationScenarioConfigEntity scenario : configRepository.findAll()) {
            if (!scenario.isEnabled() || "RESOURCE".equals(scenario.getScopeType())) {
                continue;
            }
            Integer userId = AutomationData.SCOPE_ROOM.equals(scenario.getScopeType())
                    ? roomOwners.get(scenario.getScopeId())
                    : boxOwners.get(scenario.getScopeId());
            if (userId != null) {
                usersWithAutomation.add(userId);
                enabled++;
            }
        }

        return new AutomationData.ProductAnalyticsSnapshot(
                usersWithZone,
                usersWithAutomation,
                boxes.size(),
                enabled
        );
    }

    @Transactional(readOnly = true)
    public AutomationData.ResourceStatistics getResourceStatistics(
            AuthenticatedUser user,
            Integer resourceId,
            Integer hours
    ) {
        requireAuthenticated(user);
        if (resourceId == null) {
            throw new DomainException("bad_request", "Поле resource_id обязательно");
        }
        AutomationResourceBindingEntity binding = resourceRepository.findById(resourceId)
                .orElseThrow(() -> new DomainException("not_found", "Ресурс не найден"));
        Integer ownerId = resourceOwnerId(binding);
        if (!user.isAdmin() && !Objects.equals(user.id(), ownerId)) {
            throw new DomainException("not_found", "Ресурс не найден");
        }
        if (!POWER_STATISTICS_ROLES.contains(binding.getRole())
                || !AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType())
                || binding.getZigbeeCoordinatorId() == null
                || blankToNull(binding.getZigbeeIeeeAddress()) == null) {
            throw new DomainException("bad_request", "Статистика мощности недоступна для ресурса");
        }
        ZigbeePowerStatistics statistics = zigbeeFacade.getPowerStatisticsForAutomation(
                binding.getZigbeeCoordinatorId(),
                binding.getZigbeeIeeeAddress(),
                defaultCommandProperty(binding.getRole(), binding.getCommandProperty()),
                defaultOnValue(binding.getOnValue()),
                hours,
                userFacade.getTimezone(ownerId)
        );
        return new AutomationData.ResourceStatistics(
                statistics.chartKind(),
                statistics.chartUnit(),
                statistics.points().stream()
                        .map(point -> new AutomationData.ResourceStatisticsPoint(
                                point.ts(),
                                point.value(),
                                point.rawValue()
                        ))
                        .toList(),
                statistics.energySupported(),
                statistics.daily().stream()
                        .map(day -> new AutomationData.DailyResourceStatistics(
                                day.date(),
                                day.onDurationSeconds(),
                                day.energyKwh(),
                                day.partial()
                        ))
                        .toList()
        );
    }

    @Transactional(readOnly = true)
    public AutomationData.SensorHistory getResourceSensorHistory(AuthenticatedUser user, Integer resourceId, Integer hours) {
        requireAuthenticated(user);
        if (hours == null || hours < 1) throw new DomainException("bad_request", "Укажите период в часах");
        var binding = resourceRepository.findById(resourceId)
                .filter(r -> Objects.equals(resourceOwnerId(r), user.id()))
                .orElseThrow(() -> new DomainException("not_found", "Датчик не найден в вашей ферме"));
        String unit = switch (binding.getRole()) {
            case "AIR_TEMPERATURE_SENSOR" -> "°C";
            case "AIR_HUMIDITY_SENSOR", "SOIL_MOISTURE_SENSOR" -> "%";
            case "LEAK_SENSOR" -> "boolean";
            default -> throw new DomainException("bad_request", "Этот ресурс не является датчиком");
        };
        var catalog = buildCatalog(user);
        var status = resolveResourceStatus(binding, catalog);
        List<AutomationData.ResourceStatisticsPoint> points;
        if (AutomationData.SOURCE_NATIVE_SENSOR.equals(binding.getSourceType())) {
            points = sensorFacade.getHistory(binding.getNativeSensorId(), hours, user).stream()
                    .map(p -> new AutomationData.ResourceStatisticsPoint(p.ts(), p.value(), null)).toList();
        } else if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType())) {
            var device = findZigbeeDevice(binding, catalog);
            if (device == null) throw new DomainException("not_found", "Датчик не найден");
            points = zigbeeFacade.getHistory(user, device.coordinatorId(), binding.getZigbeeIeeeAddress(), binding.getZigbeeProperty(), hours).stream()
                    .map(p -> new AutomationData.ResourceStatisticsPoint(p.ts(), p.value(), p.rawValue())).toList();
        } else throw new DomainException("bad_request", "У датчика нет истории измерений");
        var until = LocalDateTime.now(clock);
        return new AutomationData.SensorHistory(resourceId, status.label(), binding.getRole(), unit,
                until.minusHours(hours), until, points.stream().filter(p -> p.ts() != null && !p.ts().isAfter(until)
                        && !p.ts().isBefore(until.minusHours(hours))).toList());
    }

    public AutomationData.Overview getOverview(AuthenticatedUser user) {
        requireAuthenticated(user);
        Catalog catalog = buildCatalog(user);
        List<AutomationRoomEntity> rooms = user.isAdmin()
                ? roomRepository.findAllByOrderByNameAscIdAsc()
                : roomRepository.findAllByUserIdOrderByNameAscIdAsc(user.id());
        List<AutomationBoxEntity> boxes = user.isAdmin()
                ? boxRepository.findAllByOrderByNameAscIdAsc()
                : boxRepository.findAllByRoom_UserIdOrderByNameAscIdAsc(user.id());
        Map<Integer, List<AutomationBoxEntity>> boxesByRoom = boxes.stream()
                .collect(Collectors.groupingBy(AutomationBoxEntity::getRoomId));
        Map<Integer, List<AutomationBoxPlantEntity>> plantsByBox = groupPlants(boxes);
        Map<String, List<AutomationResourceBindingEntity>> resources = groupResources(rooms, boxes);
        Map<String, List<AutomationScenarioConfigEntity>> configs = groupConfigs(rooms, boxes);
        Map<String, List<AutomationScenarioStateEntity>> states = groupStates(rooms, boxes);

        List<AutomationData.Room> roomData = new ArrayList<>();
        for (AutomationRoomEntity room : rooms) {
            List<AutomationData.Box> boxData = boxesByRoom.getOrDefault(room.getId(), List.of()).stream()
                    .map(box -> toBoxData(box, plantsByBox, resources, configs, states, catalog, room.getId()))
                    .toList();
            roomData.add(toRoomData(room, boxData, resources, configs, states, catalog));
        }
        return new AutomationData.Overview(
                roomData,
                catalog.toData(),
                overviewActionLogs(user, rooms, boxes),
                new AutomationData.Settings(
                        userFacade.getTimezone(user.id()),
                        settings.getStaleSensorMinutes(),
                        settings.getManualOverrideMinutes(),
                        settings.getResourceOfflineMinutes()
                )
        );
    }

    @Transactional(readOnly = true)
    public AutomationData.FarmsOverview getFarmsOverview(AuthenticatedUser user) {
        requireAuthenticated(user);
        return buildFarmsOverview(user);
    }

    @Transactional(readOnly=true)
    public AutomationData.FarmsOverview displayedFarms(AuthenticatedUser user) {
        return activity.display(getFarmsOverview(user),user.id());
    }

    public AutomationData.FarmsOverview setUserScenariosEnabled(
            AuthenticatedUser user,
            AutomationData.SetScenariosEnabledRequest request
    ) {
        requireAuthenticated(user);
        if (request == null || request.enabled() == null) {
            throw new DomainException("bad_request", "Поле enabled обязательно");
        }
        boolean enabled = request.enabled();
        if (user.isDemo()) userFacade.lockDemoOwner(user.id()); else userFacade.lockAccount(user.id());
        if (!enabled) rules.disableAll(user);
        List<AutomationRoomEntity> farms = roomRepository.findAllByUserIdOrderByNameAscIdAsc(user.id());
        List<AutomationBoxEntity> greenhouses = boxRepository.findAllByRoom_UserIdOrderByNameAscIdAsc(user.id());
        Catalog catalog = enabled ? buildOwnedCatalog(user) : null;
        LocalDateTime now = nowUtc();
        for (AutomationBoxEntity greenhouse : greenhouses) {
            for (String scenarioType : BOX_SCENARIOS) {
                if (enabled && (!greenhouse.isEnabled() || !greenhouse.getRoom().isEnabled()
                        || !readinessForScenario(AutomationData.SCOPE_BOX, greenhouse.getId(), scenarioType,
                        greenhouse.getRoomId(), catalog).ready())) {
                    continue;
                }
                AutomationScenarioConfigEntity config = configFor(
                        AutomationData.SCOPE_BOX, greenhouse.getId(), scenarioType);
                if (config == null && !enabled) {
                    continue;
                }
                if (enabled) {
                    rules.requireFixedChannelAvailable(user, AutomationData.SCOPE_BOX, greenhouse.getId(), scenarioType);
                    validateScenarioConfig(AutomationData.SCOPE_BOX, greenhouse.getId(), scenarioType,
                            true, config == null ? defaultConfig(scenarioType) : configMap(config, scenarioType));
                }
                if (config == null) {
                    config = AutomationScenarioConfigEntity.create(
                            AutomationData.SCOPE_BOX, greenhouse.getId(), scenarioType, now);
                    config.setConfigJson(writeJson(defaultConfig(scenarioType)));
                }
                config.setEnabled(enabled);
                config.setUpdatedAt(now);
                configRepository.save(config);
            }
        }
        configRepository.flush();
        farms.forEach(this::synchronizeFarmClimateScenario);
        return buildFarmsOverview(user);
    }

    public AutomationData.FarmsOverview createUserFarm(
            AuthenticatedUser user,
            AutomationData.SaveRoomRequest request
    ) {
        requireAuthenticated(user);
        if (user.isDemo()) {
            userFacade.lockDemoOwner(user.id());
            long count = roomRepository.countByUserId(user.id());
            if (count >= demoSettings.maxFarms()) throw new DomainException("conflict", "Demo farm limit reached");
        }
        LocalDateTime now = nowUtc();
        AutomationRoomEntity farm = AutomationRoomEntity.create(
                user.id(),
                requiredName(request != null ? request.name() : null),
                now
        );
        if (request != null && request.enabled() != null) {
            farm.setEnabled(request.enabled());
        }
        roomRepository.save(farm);
        execution.initializeNewFarm(farm.getId(),user);
        return buildFarmsOverview(user);
    }

    public AutomationData.FarmsOverview updateUserFarm(
            AuthenticatedUser user,
            Integer farmId,
            AutomationData.SaveRoomRequest request
    ) {
        lockControlOwner(user.id());
        AutomationRoomEntity farm = requireOwnedFarm(user, farmId);
        if (request != null && request.name() != null) {
            farm.setName(requiredName(request.name()));
        }
        if (request != null && request.enabled() != null) {
            farm.setEnabled(request.enabled());
        }
        farm.setUpdatedAt(nowUtc());
        roomRepository.save(farm);
        return buildFarmsOverview(user);
    }

    public void deleteUserFarm(AuthenticatedUser user, Integer farmId) {
        lockControlOwner(user.id());
        deleteRoomWithResources(requireOwnedFarm(user, farmId));
    }

    public AutomationData.FarmsOverview updateFarmWeatherLocation(AuthenticatedUser user, Integer farmId,
            WeatherForecastData.Location request) {
        var farm = requireOwnedFarm(user, farmId);
        Double latitude = request == null ? null : request.latitude();
        Double longitude = request == null ? null : request.longitude();
        if (latitude == null && longitude == null) farm.setWeatherLocation(null, null, null);
        else {
            if (latitude == null || longitude == null || !Double.isFinite(latitude) || !Double.isFinite(longitude)
                    || Math.abs(latitude) > 90 || Math.abs(longitude) > 180)
                throw new DomainException("bad_request", "Укажите корректное место фермы");
            double scale = Math.pow(10, weatherSettings.coordinateDecimals());
            String label = request.label() == null ? null : request.label().trim();
            if (label != null && label.length() > 120) throw new DomainException("bad_request", "Слишком длинное название места");
            farm.setWeatherLocation(Math.rint(latitude * scale) / scale, Math.rint(longitude * scale) / scale, label);
        }
        farm.setUpdatedAt(nowUtc()); roomRepository.save(farm);
        return buildFarmsOverview(user);
    }

    public AutomationData.FarmsOverview createGreenhouse(
            AuthenticatedUser user,
            Integer farmId,
            AutomationData.SaveBoxRequest request
    ) {
        AutomationRoomEntity farm = requireOwnedFarm(user, farmId);
        if (user.isDemo()) {
            userFacade.lockDemoOwner(user.id());
            long count = boxRepository.countByRoom_UserId(user.id());
            if (count >= demoSettings.maxGreenhouses()) throw new DomainException("conflict", "Demo greenhouse limit reached");
        }
        LocalDateTime now = nowUtc();
        AutomationBoxEntity greenhouse = AutomationBoxEntity.create(
                farm,
                requiredName(request != null ? request.name() : null),
                now
        );
        if (request != null && request.enabled() != null) {
            greenhouse.setEnabled(request.enabled());
        }
        boxRepository.save(greenhouse);
        return buildFarmsOverview(user);
    }

    public int createLinkedGreenhouse(AuthenticatedUser owner,int farm,UUID key,String name,boolean enabled) {
        var room=requireOwnedFarm(owner,farm);
        lockControlOwner(owner.id());
        if (key==null || boxRepository.findAllByRoom_UserIdOrderByNameAscIdAsc(owner.id()).stream().anyMatch(b->b.getFarmLinkId().equals(key)))
            throw new DomainException("conflict","Теплица уже существует");
        var box=AutomationBoxEntity.create(room,requiredName(name),nowUtc());
        box.setEnabled(enabled);
        box.setFarmLinkId(key);
        return boxRepository.saveAndFlush(box).getId();
    }

    public AutomationData.FarmsOverview updateGreenhouse(
            AuthenticatedUser user,
            Integer greenhouseId,
            AutomationData.SaveGreenhouseRequest request
    ) {
        lockControlOwner(user.id());
        AutomationBoxEntity greenhouse = requireOwnedGreenhouse(user, greenhouseId);
        AutomationRoomEntity previousFarm = greenhouse.getRoom();
        if (request != null && request.farmId() != null
                && !Objects.equals(request.farmId(), greenhouse.getRoomId())) {
            greenhouse.setRoom(requireOwnedFarm(user, request.farmId()));
        }
        if (request != null && request.name() != null) {
            greenhouse.setName(requiredName(request.name()));
        }
        if (request != null && request.enabled() != null) {
            greenhouse.setEnabled(request.enabled());
        }
        greenhouse.setUpdatedAt(nowUtc());
        boxRepository.save(greenhouse);
        boxRepository.flush();
        if (!Objects.equals(previousFarm.getId(), greenhouse.getRoomId())) {
            synchronizeFarmClimateScenario(previousFarm);
            synchronizeFarmClimateScenario(greenhouse.getRoom());
        }
        return buildFarmsOverview(user);
    }

    public void deleteGreenhouse(AuthenticatedUser user, Integer greenhouseId) {
        lockControlOwner(user.id());
        AutomationBoxEntity greenhouse = requireOwnedGreenhouse(user, greenhouseId);
        AutomationRoomEntity farm = greenhouse.getRoom();
        Integer pumpId = automationPumpId(greenhouse.getId());
        deleteBoxResources(greenhouse.getId());
        boxRepository.delete(greenhouse);
        boxRepository.flush();
        synchronizeFarmClimateScenario(farm);
        if (pumpId != null) {
            syncAutomationPump(pumpId);
        }
    }

    @Transactional(readOnly = true)
    public AutomationData.SlotOptions slotOptions(AuthenticatedUser user, String scope, Integer scopeId, String role) {
        var overview = buildFarmsOverview(user);
        var area = slotArea(overview, scope, scopeId);
        if (role == null || !(AutomationData.SCOPE_ROOM.equals(scope) ? FARM_ROLES : GREENHOUSE_ROLES).contains(role))
            throw new DomainException("bad_request", "Роль недоступна для этой области");
        var catalog = buildOwnedCatalog(user);
        var candidates = new ArrayList<AutomationData.SlotCandidate>();
        for (var device : catalog.nativeDevices) {
            for (var sensor : device.sensors()) {
                var slot = new AutomationData.ResourceBindingRequest(role, AutomationData.SOURCE_NATIVE_SENSOR,
                        sensor.id(), null, null, null, null, null, null, null);
                addSlotCandidate(candidates, slot, sensor.label() + " · " + device.name(), catalog, overview);
            }
            for (var pump : device.pumps()) {
                var slot = new AutomationData.ResourceBindingRequest(role, AutomationData.SOURCE_NATIVE_PUMP,
                        null, pump.id(), null, null, null, null, null, null);
                addSlotCandidate(candidates, slot, pump.label() + " · " + device.name(), catalog, overview);
            }
        }
        for (var device : catalog.zigbeeDevices) {
            if (AutomationData.ROLE_WATER_PUMP.equals(role)) {
                for (var capability : device.watering()) if (capability.ready()) {
                    var control = device.controls().stream().filter(c -> capability.property().equals(c.property())).findFirst().orElse(null);
                    if (control == null || control.valueOn() == null || control.valueOff() == null) continue;
                    var slot = new AutomationData.ResourceBindingRequest(role, AutomationData.SOURCE_ZIGBEE_DEVICE,
                            null, null, device.coordinatorId(), device.ieeeAddress(), capability.property(), capability.property(),
                            control.valueOn().toString(), control.valueOff().toString());
                    addSlotCandidate(candidates, slot, device.friendlyName(), catalog, overview);
                }
            } else {
                String property = isSwitchRole(role) ? "state" : defaultProperty(role, null);
                var control = device.controls().stream().filter(c -> property.equals(c.property())).findFirst().orElse(null);
                if (isSwitchRole(role) && (control == null || control.valueOn() == null || control.valueOff() == null)) continue;
                var slot = new AutomationData.ResourceBindingRequest(role, AutomationData.SOURCE_ZIGBEE_DEVICE,
                        null, null, device.coordinatorId(), device.ieeeAddress(), property,
                        isSwitchRole(role) ? property : null, isSwitchRole(role) ? control.valueOn().toString() : null,
                        isSwitchRole(role) ? control.valueOff().toString() : null);
                addSlotCandidate(candidates, slot, device.friendlyName() + " · " + property, catalog, overview);
            }
        }
        candidates.sort(java.util.Comparator.comparing(AutomationData.SlotCandidate::label, String.CASE_INSENSITIVE_ORDER));
        return new AutomationData.SlotOptions(scope, scopeId, area.name(), area.farmName(),
                AutomationData.SCOPE_ROOM.equals(scope) ? FARM_ROLES : GREENHOUSE_ROLES, role, List.copyOf(candidates));
    }

    private void addSlotCandidate(List<AutomationData.SlotCandidate> candidates, AutomationData.ResourceBindingRequest slot,
            String label, Catalog catalog, AutomationData.FarmsOverview overview) {
        try { validateResource(slot.role(), slot, catalog); }
        catch (DomainException ex) { return; }
        candidates.add(new AutomationData.SlotCandidate(label, slot, slotPlacements(overview, slot, catalog)));
    }

    @Transactional(readOnly = true)
    public AutomationData.SlotPreview previewSlotChange(AuthenticatedUser user, AutomationData.SlotChange change) {
        if (change == null || change.slot() == null) throw new DomainException("bad_request", "Выберите устройство и роль");
        var overview = buildFarmsOverview(user);
        var area = slotArea(overview, change.scopeType(), change.scopeId());
        var candidate = slotOptions(user, change.scopeType(), change.scopeId(), change.slot().role()).candidates().stream()
                .filter(c -> c.slot().equals(change.slot())).findFirst()
                .orElseThrow(() -> new DomainException("bad_request", "Выберите совместимый вариант из актуального каталога оборудования"));
        var slot = candidate.slot();
        var moved = candidate.placements().stream().filter(p ->
                !p.scopeType().equals(change.scopeType()) || !p.scopeId().equals(change.scopeId()) || !p.role().equals(slot.role())).toList();
        if (!moved.isEmpty() && !Boolean.TRUE.equals(change.reassign()))
            throw new DomainException("conflict", "Устройство уже назначено: «" + moved.getFirst().scopeName()
                    + "», " + moved.getFirst().role() + ". Уточните переназначение и подготовьте предложение с reassign=true");
        var previous = area.slots().stream().filter(r -> r.role().equals(slot.role())).findFirst().orElse(null);
        String label = candidate.label();
        var snapshot = List.of(change.scopeType(), change.scopeId(), area.name(), area.farmName(), slot,
                previous == null ? "empty" : List.of(previous.id(), slotRequest(previous)), moved);
        String token;
        try { token = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(writeJson(List.of(change, snapshot, Objects.requireNonNullElse(label, ""))).getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
        return new AutomationData.SlotPreview(change.scopeType(), change.scopeId(), area.name(), area.farmName(), slot.role(),
                previous == null ? null : previous.label(), label, moved, token);
    }

    public AutomationData.FarmsOverview applySlotChange(AuthenticatedUser user, AutomationData.SlotChange change, String fingerprint) {
        lockControlOwner(user.id());
        var preview = previewSlotChange(user, change);
        if (!Objects.equals(preview.fingerprint(), fingerprint))
            throw new DomainException("conflict", "Назначения изменились. Подготовьте новое предложение");
        var area = slotArea(buildFarmsOverview(user), change.scopeType(), change.scopeId());
        var movedIds = preview.movedFrom().stream().map(AutomationData.SlotPlacement::bindingId).collect(Collectors.toSet());
        var slots = new ArrayList<>(area.slots().stream().filter(r -> !r.role().equals(change.slot().role()) && !movedIds.contains(r.id()))
                .map(this::slotRequest).toList());
        slots.add(change.slot());
        var request = new AutomationData.SaveZoneSlotsRequest(slots, Boolean.TRUE.equals(change.reassign()));
        return AutomationData.SCOPE_ROOM.equals(change.scopeType()) ? replaceUserFarmSlots(user, change.scopeId(), request)
                : replaceGreenhouseSlots(user, change.scopeId(), request);
    }

    private record SlotArea(String name, String farmName, List<AutomationData.ResourceBinding> slots) {}
    private SlotArea slotArea(AutomationData.FarmsOverview overview, String scope, Integer id) {
        for (var farm : overview.farms()) {
            if (AutomationData.SCOPE_ROOM.equals(scope) && farm.id().equals(id)) return new SlotArea(farm.name(), farm.name(), farm.slots());
            for (var zone : farm.greenhouses()) if (AutomationData.SCOPE_BOX.equals(scope) && zone.id().equals(id))
                return new SlotArea(zone.name(), farm.name(), zone.slots());
        }
        throw new DomainException("not_found", "Ферма или теплица не найдена");
    }
    private AutomationData.ResourceBindingRequest slotRequest(AutomationData.ResourceBinding r) {
        return new AutomationData.ResourceBindingRequest(r.role(), r.sourceType(), r.nativeSensorId(), r.nativePumpId(),
                r.zigbeeCoordinatorId(), r.zigbeeIeeeAddress(), r.zigbeeProperty(), r.commandProperty(), r.onValue(), r.offValue());
    }
    private List<AutomationData.SlotPlacement> slotPlacements(AutomationData.FarmsOverview overview,
            AutomationData.ResourceBindingRequest selected, Catalog catalog) {
        var result = new ArrayList<AutomationData.SlotPlacement>();
        String key = physicalResourceKey(selected, catalog);
        for (var farm : overview.farms()) {
            for (var r : farm.slots()) if (Objects.equals(key, physicalResourceKey(slotRequest(r), catalog)))
                result.add(new AutomationData.SlotPlacement(r.id(), "ROOM", farm.id(), farm.name(), farm.name(), r.role()));
            for (var zone : farm.greenhouses()) for (var r : zone.slots()) if (Objects.equals(key, physicalResourceKey(slotRequest(r), catalog)))
                result.add(new AutomationData.SlotPlacement(r.id(), "BOX", zone.id(), zone.name(), farm.name(), r.role()));
        }
        return List.copyOf(result);
    }

    public AutomationData.FarmsOverview replaceUserFarmSlots(
            AuthenticatedUser user,
            Integer farmId,
            AutomationData.SaveZoneSlotsRequest request
    ) {
        lockControlOwner(user.id());
        AutomationRoomEntity farm = requireOwnedFarm(user, farmId);
        List<AutomationData.ResourceBindingRequest> slots =
                request != null && request.slots() != null ? request.slots() : List.of();
        validateSlotRoles(slots, FARM_ROLES, "фермы");
        reassignConflictingSlots(
                user,
                farm,
                null,
                slots,
                request != null && Boolean.TRUE.equals(request.reassign())
        );
        replaceResources(
                AutomationData.SCOPE_ROOM,
                farm.getId(),
                new AutomationData.SaveResourcesRequest(slots),
                buildOwnedCatalog(user)
        );
        return overviewAfterRoutesChange(user,farm.getId());
    }

    public AutomationData.FarmsOverview replaceGreenhouseSlots(
            AuthenticatedUser user,
            Integer greenhouseId,
            AutomationData.SaveZoneSlotsRequest request
    ) {
        lockControlOwner(user.id());
        AutomationBoxEntity greenhouse = requireOwnedGreenhouse(user, greenhouseId);
        List<AutomationData.ResourceBindingRequest> slots =
                request != null && request.slots() != null ? request.slots() : List.of();
        validateSlotRoles(slots, GREENHOUSE_ROLES, "теплицы");
        reassignConflictingSlots(
                user,
                null,
                greenhouse,
                slots,
                request != null && Boolean.TRUE.equals(request.reassign())
        );
        Integer previousPumpId = automationPumpId(greenhouse.getId());
        replaceResources(
                AutomationData.SCOPE_BOX,
                greenhouse.getId(),
                new AutomationData.SaveResourcesRequest(slots),
                buildOwnedCatalog(user)
        );
        syncAffectedPumps(previousPumpId, automationPumpId(greenhouse.getId()));
        return overviewAfterRoutesChange(user,greenhouse.getRoomId());
    }
    private AutomationData.FarmsOverview overviewAfterRoutesChange(AuthenticatedUser user,int farmId) {
        var overview=buildFarmsOverview(user);
        if (execution.localEnabled()) {
            var farm=overview.farms().stream().filter(f->f.id()==farmId).findFirst().orElseThrow();
            execution.updateLocalRoutes(farmId, executionRoutes(user, farm, overview.resourceCatalog()), device -> {
                var status = deviceFacade.getFirmwareStatus(device);
                var state = deviceFacade.getShadowState(device);
                return status != null && status.online() && state != null && "local".equals(state.brokerRoute()) &&
                        "autonomous".equals(state.brokerMode()) && state.pump() != null && "off".equalsIgnoreCase(state.pump().status());
            });
        }
        return overview;
    }

    public AutomationData.FarmsOverview replaceGreenhousePlants(
            AuthenticatedUser user,
            Integer greenhouseId,
            AutomationData.SavePlantsRequest request
    ) {
        replaceZonePlants(user, requireOwnedGreenhouse(user, greenhouseId), request);
        return buildFarmsOverview(user);
    }

    public AutomationData.FarmsOverview updateGreenhousePlantWateringRate(
            AuthenticatedUser user,
            Integer greenhouseId,
            Integer plantId,
            AutomationData.UpdateWateringRateRequest request
    ) {
        AutomationBoxEntity greenhouse = requireOwnedGreenhouse(user, greenhouseId);
        AutomationBoxPlantEntity binding = boxPlantRepository.findByPlantId(plantId)
                .filter(item -> Objects.equals(item.getBoxId(), greenhouse.getId()))
                .orElseThrow(() -> new DomainException(
                        "not_found",
                        "Растение не находится в выбранной теплице"
                ));
        plantFacade.requireOwnedPlantInfo(plantId, user);
        Integer rate = request != null ? request.rateMlPerHour() : null;
        if (rate != null && rate <= 0) {
            throw new DomainException("bad_request", "Поле rate_ml_per_hour должно быть больше нуля");
        }
        binding.setRateMlPerHour(rate);
        boxPlantRepository.saveAndFlush(binding);
        syncAffectedPumps(automationPumpId(greenhouse.getId()));
        return buildFarmsOverview(user);
    }

    public AutomationData.FarmsOverview replaceUserFarmScenarios(
            AuthenticatedUser user,
            Integer farmId,
            AutomationData.SaveScenariosRequest request
    ) {
        AutomationRoomEntity farm = requireOwnedFarm(user, farmId);
        replaceScenarios(AutomationData.SCOPE_ROOM, farm.getId(), ROOM_SCENARIOS, request);
        return buildFarmsOverview(user);
    }

    public AutomationData.FarmsOverview replaceGreenhouseScenarios(
            AuthenticatedUser user,
            Integer greenhouseId,
            AutomationData.SaveScenariosRequest request
    ) {
        AutomationBoxEntity greenhouse = requireOwnedGreenhouse(user, greenhouseId);
        List<AutomationData.ScenarioConfigRequest> scenarios =
                request != null && request.scenarios() != null ? request.scenarios() : List.of();
        validatePublicScenarioReadiness(
                greenhouse.getRoom(),
                greenhouse,
                scenarios,
                buildOwnedCatalog(user)
        );
        replaceScenarios(
                AutomationData.SCOPE_BOX,
                greenhouse.getId(),
                BOX_SCENARIOS,
                new AutomationData.SaveScenariosRequest(scenarios)
        );
        synchronizeFarmClimateScenario(greenhouse.getRoom());
        return buildFarmsOverview(user);
    }

    @Transactional(readOnly = true)
    public AutomationData.FarmOverview getFarmOverview(AuthenticatedUser user) {
        requireAuthenticated(user);
        return buildFarmOverview(user);
    }

    public AutomationData.FarmOverview createFarm(
            AuthenticatedUser user,
            AutomationData.SaveFarmRequest request
    ) {
        requireAuthenticated(user);
        if (!roomRepository.findAllByUserIdOrderByNameAscIdAsc(user.id()).isEmpty()) {
            throw new DomainException("conflict", "Ферма уже создана");
        }
        LocalDateTime now = nowUtc();
        roomRepository.save(AutomationRoomEntity.create(
                user.id(),
                requiredName(request != null ? request.name() : null),
                now
        ));
        return buildFarmOverview(user);
    }

    public AutomationData.FarmOverview updateFarm(
            AuthenticatedUser user,
            AutomationData.SaveFarmRequest request
    ) {
        AutomationRoomEntity farm = requireLegacyFarm(user);
        farm.setName(requiredName(request != null ? request.name() : null));
        farm.setUpdatedAt(nowUtc());
        roomRepository.save(farm);
        return buildFarmOverview(user);
    }

    public AutomationData.FarmOverview createFarmZone(
            AuthenticatedUser user,
            AutomationData.SaveRoomRequest request
    ) {
        AutomationRoomEntity farm = requireLegacyFarm(user);
        LocalDateTime now = nowUtc();
        AutomationBoxEntity greenhouse = AutomationBoxEntity.create(
                farm,
                requiredName(request != null ? request.name() : null),
                now
        );
        if (request != null && request.enabled() != null) {
            greenhouse.setEnabled(request.enabled());
        }
        boxRepository.save(greenhouse);
        return buildFarmOverview(user);
    }

    public AutomationData.FarmOverview updateFarmZone(
            AuthenticatedUser user,
            Integer zoneId,
            AutomationData.SaveRoomRequest request
    ) {
        AutomationBoxEntity greenhouse = requireLegacyZone(user, zoneId);
        if (request != null && request.name() != null) {
            greenhouse.setName(requiredName(request.name()));
        }
        if (request != null && request.enabled() != null) {
            greenhouse.setEnabled(request.enabled());
        }
        greenhouse.setUpdatedAt(nowUtc());
        boxRepository.save(greenhouse);
        return buildFarmOverview(user);
    }

    public void deleteFarmZone(AuthenticatedUser user, Integer zoneId) {
        deleteBox(user, requireLegacyZone(user, zoneId).getId());
    }

    public AutomationData.FarmOverview replaceFarmZoneSlots(
            AuthenticatedUser user,
            Integer zoneId,
            AutomationData.SaveZoneSlotsRequest request
    ) {
        AutomationBoxEntity box = requireLegacyZone(user, zoneId);
        List<AutomationData.ResourceBindingRequest> slots =
                request != null && request.slots() != null ? request.slots() : List.of();
        validateSlotRoles(slots, GREENHOUSE_ROLES, "теплицы");
        reassignConflictingSlots(
                user,
                null,
                box,
                slots,
                request != null && Boolean.TRUE.equals(request.reassign())
        );

        Catalog catalog = buildOwnedCatalog(user);
        Integer previousPumpId = automationPumpId(box.getId());
        replaceResources(
                AutomationData.SCOPE_BOX,
                box.getId(),
                new AutomationData.SaveResourcesRequest(slots),
                catalog
        );
        Integer nextPumpId = automationPumpId(box.getId());
        syncAffectedPumps(previousPumpId, nextPumpId);
        return buildFarmOverview(user);
    }

    public AutomationData.FarmOverview replaceFarmZonePlants(
            AuthenticatedUser user,
            Integer zoneId,
            AutomationData.SavePlantsRequest request
    ) {
        replaceZonePlants(user, requireLegacyZone(user, zoneId), request);
        return buildFarmOverview(user);
    }

    public AutomationData.FarmOverview replaceFarmZoneScenarios(
            AuthenticatedUser user,
            Integer zoneId,
            AutomationData.SaveScenariosRequest request
    ) {
        AutomationBoxEntity box = requireLegacyZone(user, zoneId);
        AutomationRoomEntity room = box.getRoom();
        List<AutomationData.ScenarioConfigRequest> scenarios =
                request != null && request.scenarios() != null ? request.scenarios() : List.of();
        validatePublicScenarioReadiness(room, box, scenarios, buildOwnedCatalog(user));
        replaceScenarios(
                AutomationData.SCOPE_BOX,
                box.getId(),
                BOX_SCENARIOS,
                new AutomationData.SaveScenariosRequest(scenarios)
        );
        synchronizeFarmClimateScenario(room);
        return buildFarmOverview(user);
    }

    @Transactional(readOnly = true)
    public Map<Integer, AutomationData.ZoneReference> getPlantZones(
            AuthenticatedUser user,
            List<Integer> plantIds
    ) {
        requireAuthenticated(user);
        if (plantIds == null || plantIds.isEmpty()) {
            return Map.of();
        }
        Set<Integer> requestedIds = new HashSet<>(plantIds);
        Map<Integer, AutomationBoxEntity> boxesById = boxRepository
                .findAllByRoom_UserIdOrderByNameAscIdAsc(user.id())
                .stream()
                .collect(Collectors.toMap(AutomationBoxEntity::getId, Function.identity()));
        Map<Integer, AutomationData.ZoneReference> result = new HashMap<>();
        for (AutomationBoxPlantEntity binding : boxPlantRepository.findAllByPlantIdIn(plantIds)) {
            if (!requestedIds.contains(binding.getPlantId())) {
                continue;
            }
            AutomationBoxEntity greenhouse = boxesById.get(binding.getBoxId());
            if (greenhouse != null) {
                result.put(
                        binding.getPlantId(),
                        new AutomationData.ZoneReference(
                                greenhouse.getId(),
                                greenhouse.getName(),
                                greenhouse.getRoomId(),
                                greenhouse.getRoom().getName()
                        )
                );
            }
        }
        return result;
    }

    @Transactional(readOnly = true)
    public AutomationData.ZoneReference getPlantZone(AuthenticatedUser user, Integer plantId) {
        return getPlantZones(user, plantId != null ? List.of(plantId) : List.of()).get(plantId);
    }

    public PlantInfo createPlantWithPlacement(
            AuthenticatedUser user,
            PlantFacade.PlantCreateCommand command,
            Integer zoneId
    ) {
        requireAuthenticated(user);
        PlantInfo plant = plantFacade.createPlant(command, user);
        movePlantToZone(user, plant.id(), zoneId, true);
        return plant;
    }

    public PlantInfo updatePlantWithPlacement(
            AuthenticatedUser user,
            Integer plantId,
            PlantFacade.PlantUpdateCommand command,
            boolean zoneProvided,
            Integer zoneId
    ) {
        requireAuthenticated(user);
        PlantInfo plant = plantFacade.updatePlant(plantId, command, user);
        if (zoneProvided) {
            movePlantToZone(user, plant.id(), zoneId, true);
        }
        return plant;
    }

    public void deletePlantWithPlacement(AuthenticatedUser user, Integer plantId) {
        requireAuthenticated(user);
        plantFacade.requireOwnedPlantInfo(plantId, user);
        movePlantToZone(user, plantId, null, false);
        plantFacade.deletePlant(plantId, user);
    }

    public AutomationData.Overview createRoom(AuthenticatedUser user, AutomationData.SaveRoomRequest request) {
        requireAuthenticated(user);
        LocalDateTime now = nowUtc();
        AutomationRoomEntity room = AutomationRoomEntity.create(
                user.id(),
                requiredName(request != null ? request.name() : null),
                now
        );
        if (request != null && request.enabled() != null) {
            room.setEnabled(request.enabled());
        }
        roomRepository.save(room);
        return getOverview(user);
    }

    public AutomationData.Overview updateRoom(
            AuthenticatedUser user,
            Integer roomId,
            AutomationData.SaveRoomRequest request
    ) {
        AutomationRoomEntity room = requireRoom(user, roomId);
        lockControlOwner(room.getUserId());
        if (request != null && request.name() != null) {
            room.setName(requiredName(request.name()));
        }
        if (request != null && request.enabled() != null) {
            room.setEnabled(request.enabled());
        }
        room.setUpdatedAt(nowUtc());
        roomRepository.save(room);
        return getOverview(user);
    }

    public void deleteRoom(AuthenticatedUser user, Integer roomId) {
        AutomationRoomEntity room = requireRoom(user, roomId);
        deleteRoomWithResources(room);
    }

    private void deleteRoomWithResources(AutomationRoomEntity room) {
        lockControlOwner(room.getUserId());
        List<AutomationBoxEntity> boxes = boxRepository.findAllByRoom_IdOrderByNameAscIdAsc(room.getId());
        Set<Integer> pumpIds = boxes.stream()
                .map(AutomationBoxEntity::getId)
                .map(this::automationPumpId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        for (AutomationBoxEntity box : boxes) {
            deleteBoxResources(box.getId());
        }
        deleteRoomResources(room.getId());
        boxRepository.deleteAll(boxes);
        boxRepository.flush();
        roomRepository.delete(room);
        roomRepository.flush();
        pumpIds.forEach(this::syncAutomationPump);
    }

    public AutomationData.Overview createBox(
            AuthenticatedUser user,
            Integer roomId,
            AutomationData.SaveBoxRequest request
    ) {
        AutomationRoomEntity room = requireRoom(user, roomId);
        LocalDateTime now = nowUtc();
        AutomationBoxEntity box = AutomationBoxEntity.create(room, requiredName(request != null ? request.name() : null), now);
        if (request != null && request.enabled() != null) {
            box.setEnabled(request.enabled());
        }
        boxRepository.save(box);
        return getOverview(user);
    }

    public AutomationData.Overview updateBox(
            AuthenticatedUser user,
            Integer boxId,
            AutomationData.SaveBoxRequest request
    ) {
        AutomationBoxEntity box = requireBox(user, boxId);
        lockControlOwner(box.getRoom().getUserId());
        if (request != null && request.name() != null) {
            box.setName(requiredName(request.name()));
        }
        if (request != null && request.enabled() != null) {
            box.setEnabled(request.enabled());
        }
        box.setUpdatedAt(nowUtc());
        boxRepository.save(box);
        return getOverview(user);
    }

    public void deleteBox(AuthenticatedUser user, Integer boxId) {
        AutomationBoxEntity box = requireBox(user, boxId);
        lockControlOwner(box.getRoom().getUserId());
        AutomationRoomEntity farm = box.getRoom();
        Integer pumpId = automationPumpId(box.getId());
        deleteBoxResources(box.getId());
        boxRepository.delete(box);
        boxRepository.flush();
        synchronizeFarmClimateScenario(farm);
        if (pumpId != null) {
            syncAutomationPump(pumpId);
        }
    }

    public AutomationData.Overview replaceBoxPlants(
            AuthenticatedUser user,
            Integer boxId,
            AutomationData.SavePlantsRequest request
    ) {
        AutomationBoxEntity box = requireBox(user, boxId);
        Catalog catalog = buildCatalog(user);
        LocalDateTime now = nowUtc();
        List<AutomationData.BoxPlantRequest> items = boxPlantRequests(request);
        List<Integer> plantIds = items.stream().map(AutomationData.BoxPlantRequest::plantId).toList();
        Set<Integer> uniquePlantIds = new HashSet<>(plantIds);
        if (uniquePlantIds.size() != plantIds.size()) {
            throw new DomainException("bad_request", "Значения plant_ids должны быть уникальными");
        }
        for (AutomationData.BoxPlantRequest item : items) {
            Integer plantId = item.plantId();
            if (plantId == null) {
                throw new DomainException("bad_request", "Поле plant_id обязательно");
            }
            if (item.rateMlPerHour() != null && item.rateMlPerHour() <= 0) {
                throw new DomainException("bad_request", "Поле rate_ml_per_hour должно быть больше нуля");
            }
            if (!catalog.plantsById.containsKey(plantId)) {
                throw new DomainException("not_found", "Растение не найдено");
            }
        }
        boxPlantRepository.deleteAllByBox_Id(box.getId());
        List<AutomationBoxPlantEntity> rows = items.stream()
                .map(item -> AutomationBoxPlantEntity.create(box, item.plantId(), item.rateMlPerHour(), now))
                .toList();
        boxPlantRepository.saveAll(rows);
        boxPlantRepository.flush();
        Integer pumpId = automationPumpId(box.getId());
        if (pumpId != null) {
            syncAutomationPump(pumpId);
        }
        return getOverview(user);
    }

    private List<AutomationData.BoxPlantRequest> boxPlantRequests(AutomationData.SavePlantsRequest request) {
        if (request == null) {
            return List.of();
        }
        if (request.items() != null) {
            if (request.items().stream().anyMatch(Objects::isNull)) {
                throw new DomainException("bad_request", "Список items не должен содержать null");
            }
            return request.items();
        }
        if (request.plantIds() == null) {
            return List.of();
        }
        return request.plantIds().stream()
                .map(plantId -> new AutomationData.BoxPlantRequest(plantId, null))
                .toList();
    }

    public AutomationData.Overview replaceRoomResources(
            AuthenticatedUser user,
            Integer roomId,
            AutomationData.SaveResourcesRequest request
    ) {
        requireRoom(user, roomId);
        replaceResources(AutomationData.SCOPE_ROOM, roomId, request, buildCatalog(user));
        return getOverview(user);
    }

    public AutomationData.Overview replaceBoxResources(
            AuthenticatedUser user,
            Integer boxId,
            AutomationData.SaveResourcesRequest request
    ) {
        requireBox(user, boxId);
        Integer previousPumpId = automationPumpId(boxId);
        replaceResources(AutomationData.SCOPE_BOX, boxId, request, buildCatalog(user));
        Integer nextPumpId = automationPumpId(boxId);
        Set<Integer> affectedPumpIds = new HashSet<>();
        if (previousPumpId != null) {
            affectedPumpIds.add(previousPumpId);
        }
        if (nextPumpId != null) {
            affectedPumpIds.add(nextPumpId);
        }
        affectedPumpIds.forEach(this::syncAutomationPump);
        return getOverview(user);
    }

    @Transactional(readOnly = true)
    public AutomationData.ManualWateringOverview getManualWateringOverview() {
        Catalog catalog = buildCatalog();
        WateringTopology topology = buildWateringTopology(catalog);
        return buildManualWateringOverview(catalog, topology);
    }

    @Transactional(readOnly = true)
    public AutomationData.ManualWateringOverview getManualWateringOverview(AuthenticatedUser user) {
        requireAuthenticated(user);
        Catalog catalog = buildOwnedCatalog(user);
        WateringTopology topology = buildOwnedWateringTopology(user, catalog);
        return buildManualWateringOverview(catalog, topology);
    }

    private AutomationData.ManualWateringOverview buildManualWateringOverview(
            Catalog catalog,
            WateringTopology topology
    ) {
        Map<Integer, PumpSessionData.View> sessionsByPump = new HashMap<>();
        for (Integer pumpId : catalog.pumpsById.keySet()) {
            PumpSessionData.View session = pumpFacade.currentSession(pumpId);
            if (session != null) {
                sessionsByPump.put(pumpId, session);
            }
        }
        List<PumpSessionData.Probe> activeProbes = pumpFacade.listActiveSessionProbes();

        List<AutomationData.ManualWateringPump> pumps = new ArrayList<>();
        for (AutomationData.NativeDevice device : catalog.nativeDevices) {
            for (AutomationData.NativePump pump : device.pumps()) {
                PumpSessionData.View currentSession = sessionsByPump.get(pump.id());
                List<AutomationData.ManualWateringBox> boxes = topology.boxesByPump.getOrDefault(pump.id(), List.of());
                List<String> blockReasons = manualWateringBlockReasons(
                        pump,
                        device,
                        boxes,
                        currentSession,
                        activeProbes
                );
                boolean untilLeak = boxes.stream()
                        .flatMap(box -> box.leakSensors().stream())
                        .anyMatch(sensor -> Boolean.TRUE.equals(sensor.available()));
                pumps.add(new AutomationData.ManualWateringPump(
                        pump.id(),
                        pump.deviceId(),
                        device.deviceId(),
                        pump.channel(),
                        pump.label(),
                        pump.isOnline(),
                        pump.isRunning(),
                        new AutomationData.ManualWateringCapabilities(
                                blockReasons.isEmpty(),
                                blockReasons,
                                true,
                                untilLeak,
                                currentSession != null
                        ),
                        boxes,
                        currentSession
                ));
            }
        }
        for (var entry : topology.zigbeeBindings.entrySet()) {
            var binding = entry.getValue();
            if (findZigbeeDevice(binding, catalog) == null) continue;
            var target = zigbeeWateringTarget(binding);
            var executor = zigbeeFacade.resolveWateringExecutor(target, SYSTEM_ADMIN, false);
            var observed = zigbeeFacade.wateringState(target, executor.onValue(), executor.offValue());
            var current = pumpFacade.currentSession(target);
            var boxes = topology.boxesByZigbee.getOrDefault(entry.getKey(), List.of());
            List<String> reasons = new ArrayList<>();
            if (!executor.capability().ready()) reasons.add(executor.capability().reason());
            if (!observed.online()) reasons.add("Нет свежего состояния клапана");
            else if (!Boolean.FALSE.equals(observed.running()) && current == null) reasons.add("Закрытие клапана не подтверждено");
            if (current != null) reasons.add("Полив уже выполняется");
            if (boxes.stream().noneMatch(box -> !box.plants().isEmpty())) reasons.add("Добавьте растения в теплицу");
            if (boxes.stream().flatMap(box -> box.leakSensors().stream()).anyMatch(leak -> Boolean.TRUE.equals(leak.triggered()))) reasons.add("Обнаружена протечка");
            pumps.add(new AutomationData.ManualWateringPump(null, null, target.key(), null, executor.label(),
                    observed.online(), observed.running(), new AutomationData.ManualWateringCapabilities(
                    reasons.isEmpty(), reasons, true, false, current != null, executor.capability().pulse(), executor.capability().maxDurationS()),
                    boxes, current, binding.getId(), target.key()));
        }
        return new AutomationData.ManualWateringOverview(pumpFacade.sessionDefaults(), pumps);
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public PumpSessionData.View startResourceWatering(Integer resourceId, AutomationData.ManualWateringStartRequest request,
            AuthenticatedUser user) {
        var binding = ownedWateringBinding(resourceId, user);
        binding = resourceRepository.lockById(binding.getId())
                .orElseThrow(() -> new DomainException("not_found", "Ресурс уже переназначен"));
        Catalog catalog = buildOwnedCatalog(user);
        var topology = buildOwnedWateringTopology(user, catalog);
        var target = zigbeeWateringTarget(binding);
        var safe = request != null ? request : new AutomationData.ManualWateringStartRequest(null, null, null, null, null, null);
        return pumpFacade.startSession(new PumpSessionData.Start(null, PumpSessionData.SOURCE_USER_MANUAL,
                safe.mode(), safe.durationS(), safe.maxActiveDurationS(), safe.pulseEnabled(), safe.pulseRunS(), safe.pulsePauseS(),
                topology.targetsByZigbee.getOrDefault(target.key(), List.of()), null, null).withZigbeeTarget(target), user);
    }

    @Transactional(readOnly = true)
    public void validateRuleWatering(RuleData.Watering request, AuthenticatedUser user) {
        requireAuthenticated(user);
        var binding = resourceRepository.findById(request.resourceId()).orElseThrow(() -> new DomainException("not_found", "Ресурс не найден"));
        if (!Objects.equals(resourceOwnerId(binding), user.id()) || !AutomationData.ROLE_WATER_PUMP.equals(binding.getRole()))
            throw new DomainException("not_found", "Ресурс не найден");
        if (isZigbeeWatering(binding)) {
            var capability = zigbeeFacade.resolveWateringExecutor(zigbeeWateringTarget(binding), user, false).capability();
            if (request.pulseRunSeconds() != null && !capability.pulse()) throw new DomainException("unprocessable", "Этот клапан не поддерживает импульсный полив");
            if (capability.maxDurationS() != null && request.durationSeconds() > capability.maxDurationS())
                throw new DomainException("unprocessable", "Длительность превышает проверенный предел клапана");
        }
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public PumpSessionData.View startRuleWatering(RuleData.Watering request, String executionKey, AuthenticatedUser user) {
        validateRuleWatering(request, user);
        var binding = resourceRepository.lockById(request.resourceId()).orElseThrow(() -> new DomainException("not_found", "Ресурс не найден"));
        Catalog catalog = buildOwnedCatalog(user); var topology = buildOwnedWateringTopology(user, catalog);
        var start = new PumpSessionData.Start(binding.getNativePumpId(), PumpSessionData.SOURCE_AUTOMATION, PumpSessionData.MODE_TIMED,
                request.durationSeconds(), null, request.pulseRunSeconds() != null, request.pulseRunSeconds(), request.pulsePauseSeconds(),
                wateringTargets(binding, topology), null, null).withExecutionKey(executionKey);
        if (isZigbeeWatering(binding)) start = start.withZigbeeTarget(zigbeeWateringTarget(binding));
        else requireOwnedPump(binding.getNativePumpId(), catalog);
        return pumpFacade.startSession(start, user);
    }

    @Transactional(readOnly = true)
    public PumpSessionData.View ruleWateringExecution(String executionKey, AuthenticatedUser user) {
        requireAuthenticated(user); return pumpFacade.sessionExecution(executionKey, user);
    }

    @Transactional
    public void stopRuleWatering(String executionKey, AuthenticatedUser user) {
        var session = ruleWateringExecution(executionKey, user);
        if (session == null || !PumpSessionData.STATUS_ACTIVE.equals(session.status())) return;
        if (session.zigbeeTarget() != null) pumpFacade.stopSession(session.zigbeeTarget(), user);
        else pumpFacade.stopSession(session.pumpId(), user);
    }

    @Transactional
    public PumpSessionData.View stopResourceWatering(Integer resourceId, AuthenticatedUser user) {
        return pumpFacade.stopSession(zigbeeWateringTarget(ownedWateringBinding(resourceId, user)), user);
    }

    @Transactional(readOnly = true)
    public PumpSessionData.Page resourceWateringSessions(Integer resourceId, int limit, Long beforeId, AuthenticatedUser user) {
        return pumpFacade.listSessions(zigbeeWateringTarget(ownedWateringBinding(resourceId, user)), limit, beforeId);
    }

    private AutomationResourceBindingEntity ownedWateringBinding(Integer resourceId, AuthenticatedUser user) {
        requireAuthenticated(user);
        var binding = resourceRepository.findById(resourceId).orElseThrow(() -> new DomainException("not_found", "Ресурс не найден"));
        if (!Objects.equals(user.id(), resourceOwnerId(binding)) || !isZigbeeWatering(binding)) {
            throw new DomainException("not_found", "Ресурс не найден");
        }
        return binding;
    }

    private boolean isZigbeeWatering(AutomationResourceBindingEntity binding) {
        return binding != null && AutomationData.ROLE_WATER_PUMP.equals(binding.getRole())
                && AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType());
    }

    private ZigbeeWateringData.Target zigbeeWateringTarget(AutomationResourceBindingEntity binding) {
        return new ZigbeeWateringData.Target(binding.getZigbeeCoordinatorId(), binding.getZigbeeIeeeAddress(), binding.getZigbeeProperty());
    }

    private PumpSessionData.View currentWatering(AutomationResourceBindingEntity binding) {
        return isZigbeeWatering(binding) ? pumpFacade.currentSession(zigbeeWateringTarget(binding)) : pumpFacade.currentSession(binding.getNativePumpId());
    }

    private void requireWateringIdle(AutomationResourceBindingEntity binding) {
        if (!isZigbeeWatering(binding)) return;
        if (resourceRepository.lockById(binding.getId()).isEmpty()) return;
        zigbeeFacade.resolveWateringExecutor(zigbeeWateringTarget(binding), SYSTEM_ADMIN, true);
        if (currentWatering(binding) != null) {
            throw new DomainException("conflict", "Сначала остановите полив и дождитесь подтверждения закрытия клапана");
        }
    }

    private void validateZigbeeWateringConfig(AutomationResourceBindingEntity binding, Map<String, Object> cfg) {
        var executor = zigbeeFacade.resolveWateringExecutor(zigbeeWateringTarget(binding), SYSTEM_ADMIN, false);
        if (isUntilDrain(cfg) || pulseEnabled(cfg) && !executor.capability().pulse()) {
            throw new DomainException("bad_request", "Для этого клапана доступен полив по времени без импульсов");
        }
        Integer max = executor.capability().maxDurationS();
        if (max == null || integer(cfg.get("run_seconds"), 30) > max) {
            throw new DomainException("bad_request", "Длительность превышает проверенный предел клапана");
        }
    }

    private List<PumpSessionData.BoxTarget> wateringTargets(AutomationResourceBindingEntity binding, WateringTopology topology) {
        return isZigbeeWatering(binding) ? topology.targetsByZigbee.getOrDefault(zigbeeWateringTarget(binding).key(), List.of())
                : topology.targetsByPump.getOrDefault(binding.getNativePumpId(), List.of());
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public PumpSessionData.View startManualWatering(
            Integer pumpId,
            AutomationData.ManualWateringStartRequest request,
            AuthenticatedUser user
    ) {
        Catalog catalog = buildCatalog();
        WateringTopology topology = buildWateringTopology(catalog);
        AutomationData.ManualWateringStartRequest safeRequest = request != null
                ? request
                : new AutomationData.ManualWateringStartRequest(null, null, null, null, null, null);
        return pumpFacade.startSession(new PumpSessionData.Start(
                pumpId,
                PumpSessionData.SOURCE_ADMIN_MANUAL,
                safeRequest.mode(),
                safeRequest.durationS(),
                safeRequest.maxActiveDurationS(),
                safeRequest.pulseEnabled(),
                safeRequest.pulseRunS(),
                safeRequest.pulsePauseS(),
                topology.targetsByPump.getOrDefault(pumpId, List.of()),
                null,
                null
        ), user);
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public PumpStartResult startUserManualWatering(
            Integer pumpId,
            AutomationData.UserManualWateringStartRequest request,
            AuthenticatedUser user
    ) {
        AutomationData.UserManualWateringStartRequest safeRequest = request != null
                ? request
                : new AutomationData.UserManualWateringStartRequest(null, null, null, null);
        if (safeRequest.durationS() == null && safeRequest.waterVolumeL() == null) {
            throw new DomainException(
                    "bad_request",
                    "Укажите water_volume_l или duration_s для запуска полива"
            );
        }
        Catalog catalog = buildOwnedCatalog(user);
        requireOwnedPump(pumpId, catalog);
        List<PumpSessionData.BoxTarget> targets = buildOwnedWateringTopology(user, catalog)
                .targetsByPump
                .getOrDefault(pumpId, List.of());
        if (targets.isEmpty()) {
            return pumpFacade.start(
                    pumpId,
                    new PumpFacade.PumpWateringRequest(
                            safeRequest.durationS(),
                            safeRequest.waterVolumeL(),
                            safeRequest.ph(),
                            safeRequest.fertilizersPerLiter()
                    ),
                    user
            );
        }
        PumpSessionData.View session = pumpFacade.startSession(new PumpSessionData.Start(
                pumpId,
                PumpSessionData.SOURCE_USER_MANUAL,
                PumpSessionData.MODE_TIMED,
                safeRequest.durationS(),
                null,
                false,
                null,
                null,
                targets,
                safeRequest.waterVolumeL(),
                safeRequest.ph(),
                safeRequest.fertilizersPerLiter()
        ), user);
        return new PumpStartResult(session.correlationId());
    }

    @Transactional(noRollbackFor = RuntimeException.class)
    public PumpSessionData.View startUserManualWateringSession(
            Integer pumpId,
            AutomationData.ManualWateringStartRequest request,
            AuthenticatedUser user
    ) {
        Catalog catalog = buildOwnedCatalog(user);
        requireOwnedPump(pumpId, catalog);
        WateringTopology topology = buildOwnedWateringTopology(user, catalog);
        AutomationData.ManualWateringStartRequest safeRequest = request != null
                ? request
                : new AutomationData.ManualWateringStartRequest(null, null, null, null, null, null);
        return pumpFacade.startSession(new PumpSessionData.Start(
                pumpId,
                PumpSessionData.SOURCE_USER_MANUAL,
                safeRequest.mode(),
                safeRequest.durationS(),
                safeRequest.maxActiveDurationS(),
                safeRequest.pulseEnabled(),
                safeRequest.pulseRunS(),
                safeRequest.pulsePauseS(),
                topology.targetsByPump.getOrDefault(pumpId, List.of()),
                null,
                null
        ), user);
    }

    public PumpSessionData.View stopManualWatering(Integer pumpId, AuthenticatedUser user) {
        return pumpFacade.stopSession(pumpId, user);
    }

    public PumpSessionData.View stopUserManualWatering(Integer pumpId, AuthenticatedUser user) {
        Catalog catalog = buildOwnedCatalog(user);
        requireOwnedPump(pumpId, catalog);
        return pumpFacade.stopSession(pumpId, user);
    }

    @Transactional(readOnly = true)
    public PumpSessionData.Page getManualWateringSessions(Integer pumpId, int limit, Long beforeId) {
        return pumpFacade.listSessions(pumpId, limit, beforeId);
    }

    @Transactional(readOnly = true)
    public PumpSessionData.Page getUserManualWateringSessions(
            Integer pumpId,
            int limit,
            Long beforeId,
            AuthenticatedUser user
    ) {
        Catalog catalog = buildOwnedCatalog(user);
        requireOwnedPump(pumpId, catalog);
        return pumpFacade.listSessions(pumpId, limit, beforeId);
    }

    @Transactional(readOnly = true)
    public PumpSessionData.BoxStatistics getManualWateringBoxStatistics(
            Integer boxId,
            String range,
            int limit,
            Long beforeId
    ) {
        var box=requireBox(boxId);
        return pumpFacade.boxStatistics(boxId, range, limit, beforeId).withRemote(execution.liveWatering(box));
    }

    @Transactional(readOnly = true)
    public PumpSessionData.BoxStatistics getUserManualWateringBoxStatistics(
            Integer boxId,
            String range,
            int limit,
            Long beforeId,
            AuthenticatedUser user
    ) {
        var box=requireOwnedGreenhouse(user, boxId);
        return pumpFacade.boxStatistics(
                boxId,
                range,
                limit,
                beforeId,
                userFacade.getTimezone(user.id())
        ).withRemote(execution.liveWatering(box));
    }

    public AutomationData.Overview replaceRoomScenarios(
            AuthenticatedUser user,
            Integer roomId,
            AutomationData.SaveScenariosRequest request
    ) {
        requireRoom(user, roomId);
        replaceScenarios(AutomationData.SCOPE_ROOM, roomId, ROOM_SCENARIOS, request);
        return getOverview(user);
    }

    public AutomationData.Overview replaceBoxScenarios(
            AuthenticatedUser user,
            Integer boxId,
            AutomationData.SaveScenariosRequest request
    ) {
        requireBox(user, boxId);
        replaceScenarios(AutomationData.SCOPE_BOX, boxId, BOX_SCENARIOS, request);
        return getOverview(user);
    }

    public void evaluateAll() {
        Set<Integer> demoOwners = userFacade.getDemoOwnerIds();
        List<AutomationRoomEntity> rooms = roomRepository.findAllByOrderByNameAscIdAsc().stream()
                .filter(room -> !demoOwners.contains(room.getUserId()) && execution.mayRun(room.getId())).toList();
        Set<Integer> executableRooms = rooms.stream().map(AutomationRoomEntity::getId).collect(Collectors.toSet());
        List<AutomationBoxEntity> boxes = boxRepository.findAllByOrderByNameAscIdAsc().stream()
                .filter(box -> executableRooms.contains(box.getRoomId())).toList();
        evaluateZones(rooms, boxes, buildCatalog(), nowUtc());
        execution.localHeartbeat();
    }

    public void evaluateDemoOwner(Integer ownerId) {
        userFacade.requireDemoOwner(ownerId);
        Catalog catalog = buildOwnedCatalog(new AuthenticatedUser(ownerId, "demo"));
        List<AutomationRoomEntity> rooms = roomRepository.findAllByOrderByNameAscIdAsc().stream()
                .filter(room -> Objects.equals(room.getUserId(), ownerId)).toList();
        List<AutomationBoxEntity> boxes = boxRepository.findAllByOrderByNameAscIdAsc().stream()
                .filter(box -> Objects.equals(box.getRoom().getUserId(), ownerId)).toList();
        evaluateZones(rooms, boxes, catalog, nowUtc());
    }

    private void evaluateZones(List<AutomationRoomEntity> rooms, List<AutomationBoxEntity> boxes, Catalog catalog, LocalDateTime now) {
        Map<Integer, AutomationRoomEntity> roomsById = rooms.stream()
                .collect(Collectors.toMap(AutomationRoomEntity::getId, Function.identity()));
        Map<Integer, String> timezones = userFacade.getTimezones(
                rooms.stream().map(AutomationRoomEntity::getUserId).collect(Collectors.toSet())
        );

        for (AutomationBoxEntity box : boxes) {
            AutomationRoomEntity room = roomsById.get(box.getRoomId());
            String timezone = room != null
                    ? timezones.getOrDefault(room.getUserId(), settings.getTimezone())
                    : settings.getTimezone();
            evaluateBoxClimate(box, room, catalog, now);
            evaluateLightSchedule(box, catalog, now, timezone);
            evaluateWatering(box, catalog, now, timezone);
        }
        for (AutomationRoomEntity room : rooms) {
            evaluateRoomClimate(room, boxes, catalog, now);
        }
        rooms.stream().map(AutomationRoomEntity::getUserId).distinct().sorted().forEach(controls::reconcile);
    }

    @Transactional(readOnly = true)
    public void evaluateActiveWateringSessions() {
        LocalDateTime now = nowUtc();
        List<PumpSessionData.Probe> probes = pumpFacade.listActiveSessionProbes().stream()
                .filter(probe -> probe != null && (probe.zigbeeTarget() != null
                        ? !zigbeeFacade.isSimulatedCoordinator(probe.zigbeeTarget().coordinatorId())
                        : !deviceFacade.isSimulatedDevice(probe.deviceKey()))).toList();
        probes=probes.stream().filter(p -> execution.handles(p.zigbeeTarget()==null ? "gh/dev/"+p.deviceKey()
                : zigbeeFacade.wateringRoute(p.zigbeeTarget().coordinatorId()))).toList();
        if (probes.isEmpty()) return;
        advanceWatering(probes, buildCatalog(), now);
    }

    public void evaluateDemoWatering(Integer ownerId) {
        userFacade.requireDemoOwner(ownerId);
        Catalog catalog = buildOwnedCatalog(new AuthenticatedUser(ownerId, "demo"));
        Set<String> keys = catalog.nativeDevices.stream().map(AutomationData.NativeDevice::deviceId).collect(Collectors.toSet());
        advanceWatering(pumpFacade.listActiveSessionProbes().stream()
                .filter(probe -> probe != null && (probe.zigbeeTarget() != null
                        ? Objects.equals(ownerId, probe.ownerId()) : keys.contains(probe.deviceKey()))).toList(), catalog, nowUtc());
    }

    private void advanceWatering(List<PumpSessionData.Probe> probes, Catalog catalog, LocalDateTime now) {
        Map<String, AutomationData.NativeDevice> devicesByKey = catalog.nativeDevices.stream()
                .collect(Collectors.toMap(AutomationData.NativeDevice::deviceId, Function.identity()));
        for (PumpSessionData.Probe probe : probes) {
            if (probe == null) continue;
            Long sessionId = probe != null ? probe.sessionId() : null;
            try {
                AutomationData.NativeDevice device = devicesByKey.get(probe.deviceKey());
                AutomationData.NativePump pump = catalog.pumpsById.get(probe.pumpId());
                List<PumpSessionData.LeakState> leakStates = probe.leakSensors().stream()
                        .map(sensor -> currentLeakState(sensor, catalog))
                        .toList();
                pumpFacade.advanceSession(
                        sessionId,
                        new PumpSessionData.LeakProbe(
                                device != null ? device.isOnline() : Boolean.FALSE,
                                pump != null ? pump.isRunning() : null,
                                pump != null
                                        ? pump.lastSeenAt()
                                        : device != null ? device.lastSeenAt() : null,
                                leakStates
                        ),
                        now
                );
            } catch (RuntimeException ex) {
                log.warn(
                        "Obrabotka sessii poliva {} zavershilas oshibkoj: {}",
                        sessionId,
                        ex.getMessage(),
                        ex
                );
            }
        }
    }

    private void replaceResources(
            String scopeType,
            Integer scopeId,
            AutomationData.SaveResourcesRequest request,
            Catalog catalog
    ) {
        lockControlOwner(AutomationData.SCOPE_ROOM.equals(scopeType) ? requireRoom(scopeId).getUserId() : requireBox(scopeId).getRoom().getUserId());
        LocalDateTime now = nowUtc();
        List<AutomationData.ResourceBindingRequest> resources =
                request != null && request.resources() != null ? request.resources() : List.of();
        Set<String> seenRoles = new HashSet<>();
        List<AutomationResourceBindingEntity> next = new ArrayList<>();
        for (AutomationData.ResourceBindingRequest item : resources) {
            String role = normalizeRequired(item.role(), "role");
            if (!seenRoles.add(role)) {
                throw new DomainException("bad_request", "Роль ресурса должна быть уникальной");
            }
            validateRoleForScope(scopeType, role);
            validateResource(role, item, catalog);
            AutomationResourceBindingEntity entity = AutomationResourceBindingEntity.create(scopeType, scopeId, role, now);
            String sourceType = normalizeRequired(item.sourceType(), "source_type");
            entity.setSourceType(sourceType);
            entity.setNativeSensorId(item.nativeSensorId());
            entity.setNativePumpId(item.nativePumpId());
            if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(sourceType)) {
                UUID publicCoordinatorId = resolveCoordinatorPublicId(catalog, item.zigbeeCoordinatorId());
                Integer coordinatorId = catalog.coordinatorInternalByPublic.get(publicCoordinatorId);
                if (coordinatorId == null) {
                    throw new DomainException("bad_request", "Координатор Zigbee не найден");
                }
                entity.setZigbeeCoordinatorId(coordinatorId);
            }
            entity.setZigbeeIeeeAddress(blankToNull(item.zigbeeIeeeAddress()));
            entity.setZigbeeProperty(defaultProperty(role, item.zigbeeProperty()));
            entity.setCommandProperty(defaultCommandProperty(role, item.commandProperty()));
            entity.setOnValue(defaultOnValue(item.onValue()));
            entity.setOffValue(defaultOffValue(item.offValue()));
            next.add(entity);
        }
        validateResourcesAgainstScenarios(scopeType, scopeId, next, catalog);
        var previousWatering = resource(scopeType, scopeId, AutomationData.ROLE_WATER_PUMP);
        if (isZigbeeWatering(previousWatering)) {
            resourceRepository.lockById(previousWatering.getId());
            var replacement = next.stream().filter(this::isZigbeeWatering).findFirst().orElse(null);
            if (replacement == null || !zigbeeWateringTarget(previousWatering).equals(zigbeeWateringTarget(replacement))) {
                requireWateringIdle(previousWatering);
            }
        }
        var previous = resourceRepository.findAllByScopeTypeAndScopeId(scopeType, scopeId);
        var kept = new HashSet<Integer>();
        for (int i = 0; i < next.size(); i++) {
            var replacement = next.get(i);
            var unchanged = previous.stream().filter(old -> sameBinding(old, replacement)).findFirst().orElse(null);
            if (unchanged != null) { next.set(i, unchanged); kept.add(unchanged.getId()); }
        }
        var removed = previous.stream().filter(old -> !kept.contains(old.getId())).toList();
        removed.forEach(old -> configRepository.deleteAllByScopeTypeAndScopeId("RESOURCE", old.getId()));
        resourceRepository.deleteAll(removed);
        resourceRepository.flush();
        resourceRepository.saveAll(next);
    }

    private boolean sameBinding(AutomationResourceBindingEntity a, AutomationResourceBindingEntity b) {
        return Objects.equals(a.getRole(), b.getRole()) && Objects.equals(a.getSourceType(), b.getSourceType())
                && Objects.equals(a.getNativeSensorId(), b.getNativeSensorId()) && Objects.equals(a.getNativePumpId(), b.getNativePumpId())
                && Objects.equals(a.getZigbeeCoordinatorId(), b.getZigbeeCoordinatorId())
                && Objects.equals(a.getZigbeeIeeeAddress(), b.getZigbeeIeeeAddress())
                && Objects.equals(a.getZigbeeProperty(), b.getZigbeeProperty()) && Objects.equals(a.getCommandProperty(), b.getCommandProperty())
                && Objects.equals(a.getOnValue(), b.getOnValue()) && Objects.equals(a.getOffValue(), b.getOffValue());
    }

    private void replaceScenarios(
            String scopeType,
            Integer scopeId,
            List<String> allowedTypes,
            AutomationData.SaveScenariosRequest request
    ) {
        lockControlOwner(AutomationData.SCOPE_ROOM.equals(scopeType) ? requireRoom(scopeId).getUserId() : requireBox(scopeId).getRoom().getUserId());
        LocalDateTime now = nowUtc();
        List<AutomationData.ScenarioConfigRequest> scenarios =
                request != null && request.scenarios() != null ? request.scenarios() : List.of();
        Set<String> seen = new HashSet<>();
        for (AutomationData.ScenarioConfigRequest item : scenarios) {
            String scenarioType = normalizeRequired(item.scenarioType(), "scenario_type");
            if (!allowedTypes.contains(scenarioType)) {
                throw new DomainException("bad_request", "Тип сценария недоступен для этой области");
            }
            if (!seen.add(scenarioType)) {
                throw new DomainException("bad_request", "Тип сценария должен быть уникальным");
            }
            AutomationScenarioConfigEntity entity = configRepository
                    .findByScopeTypeAndScopeIdAndScenarioType(scopeType, scopeId, scenarioType)
                    .orElseGet(() -> AutomationScenarioConfigEntity.create(scopeType, scopeId, scenarioType, now));
            Map<String, Object> mergedConfig = mergeDefaults(scenarioType, item.config());
            if (AutomationData.SCENARIO_WATERING.equals(scenarioType) && wateringPlans.supports(mergedConfig)) {
                var old = readJsonMap(entity.getConfigJson());
                Object confirmation = mergedConfig.remove("calibration_request");
                mergedConfig.remove("calibration_binding_key");
                mergedConfig.remove("calibration_confirmed_at");
                if (confirmation instanceof String text && !text.isBlank()) {
                    var soil = resource(scopeType, scopeId, AutomationData.ROLE_SOIL_MOISTURE_SENSOR);
                    String key = soilBindingKey(soil);
                    if (key == null) throw new DomainException("bad_request", "Сначала назначьте датчик почвы");
                    mergedConfig.put("calibration_binding_key", key);
                    mergedConfig.put("calibration_confirmed_at", now.toString());
                } else if (Objects.equals(asDouble(old.get("wet_anchor")), asDouble(mergedConfig.get("wet_anchor")))
                        && Objects.equals(asDouble(old.get("dry_anchor")), asDouble(mergedConfig.get("dry_anchor")))) {
                    if (old.get("calibration_binding_key") != null) mergedConfig.put("calibration_binding_key", old.get("calibration_binding_key"));
                    if (old.get("calibration_confirmed_at") != null) mergedConfig.put("calibration_confirmed_at", old.get("calibration_confirmed_at"));
                }
            }
            validateScenarioConfig(scopeType, scopeId, scenarioType, Boolean.TRUE.equals(item.enabled()), mergedConfig);
            if (Boolean.TRUE.equals(item.enabled())) {
                Integer owner = AutomationData.SCOPE_ROOM.equals(scopeType) ? requireRoom(scopeId).getUserId() : requireBox(scopeId).getRoom().getUserId();
                rules.requireFixedChannelAvailable(new AuthenticatedUser(owner, userFacade.isDemoOwner(owner) ? "demo" : "user"), scopeType, scopeId, scenarioType);
            }
            entity.setEnabled(Boolean.TRUE.equals(item.enabled()));
            entity.setConfigJson(writeJson(mergedConfig));
            entity.setUpdatedAt(now);
            configRepository.save(entity);
        }
    }

    private void validateScenarioConfig(
            String scopeType,
            Integer scopeId,
            String scenarioType,
            boolean enabled,
            Map<String, Object> cfg
    ) {
        if (AutomationData.SCENARIO_BOX_CLIMATE.equals(scenarioType)) {
            validateBoxClimateConfig(cfg);
            return;
        }
        if (!AutomationData.SCENARIO_WATERING.equals(scenarioType)) {
            return;
        }
        validateWateringConfig(scopeType, scopeId, enabled, cfg);
    }

    private void validateBoxClimateConfig(Map<String, Object> cfg) {
        String exhaustMode = Objects.toString(cfg.get("exhaust_mode"), "temperature");
        if (!Set.of("temperature", "humidity", AutomationData.EXHAUST_MODE_COMBINED).contains(exhaustMode))
            throw new DomainException("bad_request", "Выберите источник управления обдувом");
        if (!"temperature".equals(exhaustMode)) {
            double humidity = requiredFiniteNumber(cfg, "exhaust_humidity_above_percent");
            if (humidity < 0 || humidity > 100) throw new DomainException("bad_request", "Порог влажности должен быть от 0 до 100%");
        }
        double exhaustOnAbove = requiredFiniteNumber(cfg, "max_c");
        double exhaustOffBelow = requiredFiniteNumber(cfg, "exhaust_off_below_c");
        double requestAbove = requiredFiniteNumber(cfg, "ac_request_above_c");
        double requestClearBelow = requiredFiniteNumber(cfg, "ac_clear_below_c");
        if (exhaustOffBelow >= exhaustOnAbove) {
            throw new DomainException(
                    "bad_request",
                    "Порог выключения обдува должен быть ниже порога включения"
            );
        }
        if (requestClearBelow >= requestAbove) {
            throw new DomainException(
                    "bad_request",
                    "Порог снятия запроса должен быть ниже порога его создания"
            );
        }
    }

    private double requiredFiniteNumber(Map<String, Object> cfg, String field) {
        Double value = asDouble(cfg.get(field));
        if (value == null || !Double.isFinite(value)) {
            throw new DomainException("bad_request", "Поле " + field + " должно быть числом");
        }
        return value;
    }

    private void validateWateringConfig(
            String scopeType,
            Integer scopeId,
            boolean enabled,
            Map<String, Object> cfg
    ) {
        if (!AutomationData.SCOPE_BOX.equals(scopeType)) {
            return;
        }
        wateringPlans.validate(cfg);
        String stopMode = String.valueOf(cfg.getOrDefault("stop_mode", STOP_MODE_FIXED_DURATION));
        if (!STOP_MODE_FIXED_DURATION.equals(stopMode) && !STOP_MODE_UNTIL_DRAIN.equals(stopMode)) {
            throw new DomainException("bad_request", "Некорректный режим остановки");
        }
        var watering = resource(scopeType, scopeId, AutomationData.ROLE_WATER_PUMP);
        if (isZigbeeWatering(watering)) {
            validateZigbeeWateringConfig(watering, cfg);
            return;
        }
        if (!STOP_MODE_UNTIL_DRAIN.equals(stopMode)) {
            return;
        }
        if (number(cfg.get("max_run_minutes"), 0.0) <= 0.0) {
            throw new DomainException("bad_request", "Параметр max_run_minutes обязателен для режима until_drain");
        }
        if (number(cfg.get("pulse_run_minutes"), 3.0) <= 0.0 || number(cfg.get("pulse_pause_minutes"), 5.0) <= 0.0) {
            throw new DomainException("bad_request", "Интервалы импульсного полива должны быть больше нуля");
        }
        Catalog catalog = buildCatalog();
        Integer pumpId = automationPumpId(scopeId);
        if (pumpId == null || !hasConfiguredLeakSensorForPump(pumpId, null, catalog)) {
            throw new DomainException("bad_request", "Для режима until_drain нужен датчик LEAK_SENSOR");
        }
    }

    private void validateResourcesAgainstScenarios(
            String scopeType,
            Integer scopeId,
            List<AutomationResourceBindingEntity> nextResources,
            Catalog catalog
    ) {
        if (!AutomationData.SCOPE_BOX.equals(scopeType)) {
            return;
        }
        AutomationScenarioConfigEntity config = configFor(scopeType, scopeId, AutomationData.SCENARIO_WATERING);
        if (config == null || !config.isEnabled()) {
            return;
        }
        Map<String, Object> cfg = configMap(config, AutomationData.SCENARIO_WATERING);
        nextResources.stream().filter(this::isZigbeeWatering).forEach(binding -> validateZigbeeWateringConfig(binding, cfg));
        if (!isUntilDrain(cfg)) {
            return;
        }
        Integer pumpId = nextResources.stream()
                .filter(resource -> AutomationData.ROLE_WATER_PUMP.equals(resource.getRole()))
                .map(AutomationResourceBindingEntity::getNativePumpId)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
        boolean hasLeakSensor = nextResources.stream()
                .filter(resource -> AutomationData.ROLE_LEAK_SENSOR.equals(resource.getRole()))
                .map(resource -> resolveResourceStatus(resource, catalog))
                .anyMatch(ResourceStatus::ready);
        if (!hasLeakSensor && (pumpId == null || !hasConfiguredLeakSensorForPump(pumpId, scopeId, catalog))) {
            throw new DomainException("bad_request", "LEAK_SENSOR nel'zya ubrat' pri until_drain");
        }
    }

    private void evaluateBoxClimate(
            AutomationBoxEntity box,
            AutomationRoomEntity room,
            Catalog catalog,
            LocalDateTime now
    ) {
        AutomationScenarioConfigEntity config = configFor(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_BOX_CLIMATE);
        AutomationScenarioStateEntity state = stateFor(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_BOX_CLIMATE, now);
        Map<String, Object> runtime = runtimeMap(state);
        AutomationData.Readiness readiness = boxClimateReadiness(box.getId(), catalog);
        if (!box.isEnabled() || room == null || !room.isEnabled()) {
            updateAcControlRuntime(runtime, AC_PHASE_DISABLED, null, 0, null);
            state.setRuntimeJson(writeJson(runtime));
            markState(state, "disabled", "Теплица или ферма выключена", false, now);
            return;
        }
        if (config == null || !config.isEnabled()) {
            updateAcControlRuntime(runtime, AC_PHASE_DISABLED, null, 0, null);
            state.setRuntimeJson(writeJson(runtime));
            markState(state, "disabled", "Сценарий выключен", false, now);
            return;
        }
        Map<String, Object> cfg = configMap(config, AutomationData.SCENARIO_BOX_CLIMATE);
        String exhaustMode = Objects.toString(cfg.get("exhaust_mode"), "temperature");
        if ("humidity".equals(exhaustMode) || AutomationData.EXHAUST_MODE_COMBINED.equals(exhaustMode)) {
            evaluateClimateWithHumidity(box, catalog, state, runtime, cfg, exhaustMode, now);
            return;
        }
        runtime.remove("exhaust_unavailable_reason");
        runtime.remove("cooling_unavailable_reason");
        runtime.remove("air_humidity_at");
        runtime.remove("air_humidity_minutes");
        runtime.remove("air_temperature_at");
        runtime.remove("air_temperature_minutes");
        if (!readiness.ready()) {
            updateAcControlRuntime(
                    runtime,
                    AC_PHASE_UNAVAILABLE,
                    state.isAcRequestActive() ? "ON" : "OFF",
                    state.isAcRequestActive() ? 1 : 0,
                    null
            );
            state.setRuntimeJson(writeJson(runtime));
            markState(state, "unready", readiness.reason(), state.isAcRequestActive(), now);
            return;
        }

        AutomationResourceBindingEntity tempBinding = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_AIR_TEMPERATURE_SENSOR);
        AutomationResourceBindingEntity exhaustBinding = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_EXHAUST_SWITCH);
        var owner = new AuthenticatedUser(box.getRoom().getUserId(), userFacade.isDemoOwner(box.getRoom().getUserId()) ? "demo" : "user");
        SensorValue temperature = climateObservation(tempBinding, catalog, owner, now, runtime, "air_temperature");
        if (temperature == null) {
            updateAcControlRuntime(
                    runtime,
                    AC_PHASE_UNAVAILABLE,
                    state.isAcRequestActive() ? "ON" : "OFF",
                    state.isAcRequestActive() ? 1 : 0,
                    null
            );
            state.setRuntimeJson(writeJson(runtime));
            markState(state, "stale", "Нет актуальной температуры теплицы", state.isAcRequestActive(), now);
            return;
        }

        double value = temperature.value();
        double max = number(cfg.get("max_c"), 28.0);
        double exhaustOffBelow = number(cfg.get("exhaust_off_below_c"), 27.0);
        boolean exhaustShouldBeOn = value > max;
        boolean exhaustShouldBeOff = value < exhaustOffBelow;
        if (exhaustShouldBeOn) {
            sendSwitchIfNeeded(exhaustBinding, true, catalog, AutomationData.SCENARIO_BOX_CLIMATE,
                    AutomationData.SCOPE_BOX, box.getId(), "Температура " + value + " °C", now, null);
            runtime.put("exhaust_desired_state", "ON");
        } else if (exhaustShouldBeOff) {
            sendSwitchIfNeeded(exhaustBinding, false, catalog, AutomationData.SCENARIO_BOX_CLIMATE,
                    AutomationData.SCOPE_BOX, box.getId(), "Температура " + value + " °C", now, null);
            runtime.put("exhaust_desired_state", "OFF");
        } else {
            Boolean prior = previousTemperatureExhaustDemand(runtime);
            if (prior != null) {
                sendSwitchIfNeeded(exhaustBinding, prior, catalog, AutomationData.SCENARIO_BOX_CLIMATE,
                        AutomationData.SCOPE_BOX, box.getId(), "Сохраняется выбранное климатом состояние в зоне гистерезиса", now, null);
                runtime.put("exhaust_desired_state", prior ? "ON" : "OFF");
            } else {
                runtime.remove("exhaust_desired_state");
            }
        }

        runtime.put("exhaust_mode", "temperature");
        runtime.remove("exhaust_temperature_demand");
        boolean acRequest = evaluateBoxCooling(box, catalog, state, runtime, cfg, value, now);
        runtime.remove("last_temperature");
        runtime.remove("last_temperature_at");
        runtime.remove("last_local_ac_request_at");
        runtime.remove("last_local_ac_action_at");
        state.setRuntimeJson(writeJson(runtime));
        markState(state, "active", null, acRequest, now);
    }

    private boolean evaluateBoxCooling(AutomationBoxEntity box, Catalog catalog, AutomationScenarioStateEntity state,
            Map<String, Object> runtime, Map<String, Object> cfg, double value, LocalDateTime now) {
        double acAbove = number(cfg.get("ac_request_above_c"), 29.0);
        double acClear = number(cfg.get("ac_clear_below_c"), 27.0);
        boolean acRequest = state.isAcRequestActive();
        if (value > acAbove) {
            acRequest = true;
        }
        if (value <= acClear) {
            acRequest = false;
        }

        AutomationResourceBindingEntity localAc =
                resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_AC_SWITCH);
        ResourceStatus localAcStatus = resolveResourceStatus(localAc, catalog);
        controlAirConditioner(
                localAc,
                localAcStatus,
                acRequest ? 1 : 0,
                catalog,
                AutomationData.SCENARIO_BOX_CLIMATE,
                AutomationData.SCOPE_BOX,
                box.getId(),
                "Теплице требуется охлаждение",
                "Запрос теплицы на охлаждение снят",
                runtime,
                now
        );
        return acRequest;
    }

    private Boolean previousTemperatureExhaustDemand(Map<String, Object> runtime) {
        String previousMode = Objects.toString(runtime.get("exhaust_mode"), "temperature");
        if (AutomationData.EXHAUST_MODE_COMBINED.equals(previousMode)) {
            return runtime.get("exhaust_temperature_demand") instanceof Boolean value ? value : null;
        }
        if (!"temperature".equals(previousMode)) return null;
        return switch (Objects.toString(runtime.get("exhaust_desired_state"), "")) {
            case "ON" -> true;
            case "OFF" -> false;
            default -> null;
        };
    }

    private void evaluateClimateWithHumidity(AutomationBoxEntity box, Catalog catalog, AutomationScenarioStateEntity state,
            Map<String, Object> runtime, Map<String, Object> cfg, String exhaustMode, LocalDateTime now) {
        var owner = new AuthenticatedUser(box.getRoom().getUserId(), userFacade.isDemoOwner(box.getRoom().getUserId()) ? "demo" : "user");
        var fan = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_EXHAUST_SWITCH);
        var humidityBinding = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_AIR_HUMIDITY_SENSOR);
        var temperatureBinding = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_AIR_TEMPERATURE_SENSOR);
        var humidity = climateObservation(humidityBinding, catalog, owner, now, runtime, "air_humidity");
        var temperature = climateObservation(temperatureBinding, catalog, owner, now, runtime, "air_temperature");
        boolean combined = AutomationData.EXHAUST_MODE_COMBINED.equals(exhaustMode);
        boolean humidityAvailable = humidity != null && humidity.value() >= 0 && humidity.value() <= 100;
        double humidityThreshold = number(cfg.get("exhaust_humidity_above_percent"), 60.0);
        boolean humidityDemand = humidityAvailable && humidity.value() > humidityThreshold;
        Boolean temperatureDemand = combined ? previousTemperatureExhaustDemand(runtime) : null;
        if (combined && temperature != null) {
            double value = temperature.value();
            if (value > number(cfg.get("max_c"), 28.0)) temperatureDemand = true;
            else if (value < number(cfg.get("exhaust_off_below_c"), 27.0)) temperatureDemand = false;
        }
        if (temperatureDemand == null) runtime.remove("exhaust_temperature_demand");
        else runtime.put("exhaust_temperature_demand", temperatureDemand);
        boolean freshTemperatureDemand = temperature != null && Boolean.TRUE.equals(temperatureDemand);
        boolean exhaustRequested = humidityDemand || freshTemperatureDemand;
        String fanIssue = null;
        if (!resolveResourceStatus(fan, catalog).ready()) fanIssue = "Нужен переключатель обдува";
        else if (!exhaustRequested) {
            if (!humidityAvailable) fanIssue = "Нет актуальной влажности воздуха";
            else if (combined && temperature == null) fanIssue = "Нет актуальной температуры теплицы";
        }
        String sourceId = AutomationData.SCOPE_BOX + ":" + box.getId() + ":" + AutomationData.SCENARIO_BOX_CLIMATE;
        if (fanIssue == null && exhaustRequested) {
            String reason;
            if (humidityDemand && freshTemperatureDemand) reason = "Температура и влажность требуют обдува";
            else if (freshTemperatureDemand) reason = "Температура " + temperature.value() + " °C";
            else reason = "Влажность воздуха " + humidity.value() + "% выше порога " + cfg.get("exhaust_humidity_above_percent") + "%";
            sendSwitchIfNeeded(fan, true, catalog, AutomationData.SCENARIO_BOX_CLIMATE, AutomationData.SCOPE_BOX, box.getId(),
                    reason, now, null);
            runtime.put("exhaust_desired_state", "ON");
        } else {
            String released = combined ? "Температура и влажность не требуют обдува"
                    : "Влажность не выше порога, требование обдува снято";
            controls.releaseScenario(fan == null ? null : fan.getId(), owner, sourceId, fanIssue == null ? released : fanIssue);
            runtime.put("exhaust_desired_state", "RELEASED");
        }
        if (fanIssue == null) runtime.remove("exhaust_unavailable_reason"); else runtime.put("exhaust_unavailable_reason", fanIssue);
        boolean acRequest = state.isAcRequestActive();
        var localAc = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_AC_SWITCH);
        boolean thermalConfigured = temperatureBinding != null || localAc != null || acRequest;
        if (temperature != null) {
            acRequest = evaluateBoxCooling(box, catalog, state, runtime, cfg, temperature.value(), now);
            runtime.remove("cooling_unavailable_reason");
        } else {
            if (thermalConfigured) runtime.put("cooling_unavailable_reason", "Нет актуальной температуры теплицы");
            else runtime.remove("cooling_unavailable_reason");
            controls.releaseScenario(localAc == null ? null : localAc.getId(), owner, sourceId, "Нет актуальной температуры теплицы");
            updateAcControlRuntime(runtime, AC_PHASE_UNAVAILABLE, acRequest ? "ON" : "OFF", acRequest ? 1 : 0, null);
        }
        runtime.put("exhaust_mode", exhaustMode);
        state.setRuntimeJson(writeJson(runtime));
        boolean anyInput = fanIssue == null || temperature != null;
        markState(state, anyInput ? "active" : "stale", anyInput ? null : fanIssue, acRequest, now);
    }

    private int climateMinutes(AutomationResourceBindingEntity binding, Catalog catalog) {
        if (binding != null && AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType())) {
            var device = findZigbeeDevice(binding, catalog);
            if (device != null && device.definition() instanceof Map<?, ?> definition && definition.get("model") instanceof String model)
                return settings.climateMinutes(model);
        }
        return settings.getStaleSensorMinutes();
    }

    private SensorValue climateObservation(AutomationResourceBindingEntity binding, Catalog catalog, AuthenticatedUser owner,
            LocalDateTime now, Map<String, Object> runtime, String key) {
        runtime.remove(key + "_at");
        runtime.remove(key + "_minutes");
        if (binding == null) return null;
        var status = resolveResourceStatus(binding, catalog);
        if (!status.ready()) return null;
        int minutes = climateMinutes(binding, catalog);
        runtime.put(key + "_minutes", minutes);
        boolean available = !status.connectionWarning();
        SensorValue value;
        if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType())) {
            var observation = zigbeeFacade.controlObservation(owner, catalog.coordinatorPublicByInternal.get(binding.getZigbeeCoordinatorId()),
                    binding.getZigbeeIeeeAddress(), binding.getZigbeeProperty());
            if (observation == null) return null;
            available &= observation.online();
            value = new SensorValue(asDouble(observation.value()), observation.observedAt());
        } else value = readSensorValue(binding, catalog);
        if (value == null || value.value() == null || !Double.isFinite(value.value()) || value.ts() == null || value.ts().isAfter(now)) return null;
        runtime.put(key + "_at", value.ts().toInstant(ZoneOffset.UTC).toString());
        return !available || value.ts().isBefore(now.minusMinutes(minutes)) ? null : value;
    }

    private void evaluateRoomClimate(
            AutomationRoomEntity room,
            List<AutomationBoxEntity> allBoxes,
            Catalog catalog,
            LocalDateTime now
    ) {
        AutomationScenarioConfigEntity config = configFor(AutomationData.SCOPE_ROOM, room.getId(), AutomationData.SCENARIO_ROOM_CLIMATE);
        AutomationScenarioStateEntity state = stateFor(AutomationData.SCOPE_ROOM, room.getId(), AutomationData.SCENARIO_ROOM_CLIMATE, now);
        List<AutomationScenarioStateEntity> pendingRequests = allBoxes.stream()
                .filter(box -> Objects.equals(box.getRoomId(), room.getId()))
                .filter(box -> !canHandleCoolingLocally(box.getId(), catalog))
                .map(box -> stateRepository.findByScopeTypeAndScopeIdAndScenarioType(
                        AutomationData.SCOPE_BOX,
                        box.getId(),
                        AutomationData.SCENARIO_BOX_CLIMATE
                ).orElse(null))
                .filter(Objects::nonNull)
                .filter(AutomationScenarioStateEntity::isAcRequestActive)
                .toList();
        boolean hasRequest = !pendingRequests.isEmpty();
        Map<String, Object> runtime = runtimeMap(state);
        runtime.put("pending_request_count", pendingRequests.size());
        state.setRuntimeJson(writeJson(runtime));

        AutomationData.Readiness readiness = roomClimateReadiness(room.getId(), allBoxes, catalog);
        if (!room.isEnabled()) {
            updateAcControlRuntime(runtime, AC_PHASE_DISABLED, null, pendingRequests.size(), null);
            state.setRuntimeJson(writeJson(runtime));
            markState(state, "disabled", "Ферма выключена", hasRequest, now);
            return;
        }
        if (config == null || !config.isEnabled()) {
            updateAcControlRuntime(runtime, AC_PHASE_DISABLED, null, pendingRequests.size(), null);
            state.setRuntimeJson(writeJson(runtime));
            markState(state, "disabled", "Сценарий выключен", hasRequest, now);
            return;
        }
        if (!readiness.ready()) {
            updateAcControlRuntime(
                    runtime,
                    AC_PHASE_UNAVAILABLE,
                    hasRequest ? "ON" : "OFF",
                    pendingRequests.size(),
                    null
            );
            state.setRuntimeJson(writeJson(runtime));
            markState(state, "unready", readiness.reason(), hasRequest, now);
            return;
        }

        AutomationResourceBindingEntity acBinding = resource(AutomationData.SCOPE_ROOM, room.getId(), AutomationData.ROLE_AC_SWITCH);
        ResourceStatus acStatus = resolveResourceStatus(acBinding, catalog);
        controlAirConditioner(
                acBinding,
                acStatus,
                pendingRequests.size(),
                catalog,
                AutomationData.SCENARIO_ROOM_CLIMATE,
                AutomationData.SCOPE_ROOM,
                room.getId(),
                "Есть запрос теплицы на охлаждение",
                "Запросов теплиц на охлаждение нет",
                runtime,
                now
        );
        runtime.remove("last_request_at");
        state.setRuntimeJson(writeJson(runtime));
        markState(state, "active", null, hasRequest, now);
    }

    private void evaluateLightSchedule(
            AutomationBoxEntity box,
            Catalog catalog,
            LocalDateTime now,
            String timezone
    ) {
        AutomationScenarioConfigEntity config = configFor(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_LIGHT_SCHEDULE);
        AutomationScenarioStateEntity state = stateFor(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_LIGHT_SCHEDULE, now);
        AutomationData.Readiness readiness = lightReadiness(box.getId(), catalog);
        if (!box.isEnabled()) {
            markState(state, "disabled", "Теплица выключена", false, now);
            return;
        }
        if (config == null || !config.isEnabled()) {
            markState(state, "disabled", "Сценарий выключен", false, now);
            return;
        }
        if (!readiness.ready()) {
            markState(state, "unready", readiness.reason(), false, now);
            return;
        }

        Map<String, Object> cfg = configMap(config, AutomationData.SCENARIO_LIGHT_SCHEDULE);
        boolean shouldBeOn = isLightScheduleActive(cfg, now, timezone);
        AutomationResourceBindingEntity lightBinding = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_LIGHT_SWITCH);
        sendSwitchIfNeeded(lightBinding, shouldBeOn, catalog, AutomationData.SCENARIO_LIGHT_SCHEDULE,
                AutomationData.SCOPE_BOX, box.getId(), shouldBeOn ? "Расписание включения" : "Расписание выключения", now, null);
        markState(state, "active", null, false, now);
    }

    private void evaluateWatering(
            AutomationBoxEntity box,
            Catalog catalog,
            LocalDateTime now,
            String timezone
    ) {
        AutomationScenarioConfigEntity config = configFor(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_WATERING);
        AutomationScenarioStateEntity state = stateFor(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_WATERING, now);
        if (config != null && wateringPlans.supports(configMap(config, AutomationData.SCENARIO_WATERING))) {
            evaluatePlannedWatering(box, config, state, catalog, now, timezone);
            return;
        }
        AutomationData.Readiness readiness = wateringReadiness(box.getId(), catalog);
        if (hasActiveWateringSession(state)) {
            Map<String, Object> legacyRuntime = runtimeMap(state);
            clearWateringRuntime(legacyRuntime);
            state.setRuntimeJson(writeJson(legacyRuntime));
        }
        if (!box.isEnabled()) {
            markState(state, "disabled", "Теплица выключена", false, now);
            return;
        }
        if (config == null || !config.isEnabled()) {
            markState(state, "disabled", "Сценарий выключен", false, now);
            return;
        }
        if (!readiness.ready()) {
            markState(state, "unready", readiness.reason(), false, now);
            return;
        }
        Map<String, Object> cfg = configMap(config, AutomationData.SCENARIO_WATERING);
        boolean untilDrain = isUntilDrain(cfg);
        AutomationResourceBindingEntity pumpBinding = resource(
                AutomationData.SCOPE_BOX,
                box.getId(),
                AutomationData.ROLE_WATER_PUMP
        );
        WateringTopology topology = buildWateringTopology(catalog);
        boolean hasAvailableLeakSensor = pumpBinding != null
                && wateringTargets(pumpBinding, topology).stream()
                .flatMap(target -> target.leakSensors().stream())
                .anyMatch(sensor -> Boolean.TRUE.equals(sensor.available()));
        if (untilDrain && !hasAvailableLeakSensor) {
            markState(state, "unready", "Нужен доступный датчик LEAK_SENSOR", false, now);
            return;
        }
        if (pumpBinding != null && currentWatering(pumpBinding) != null) {
            markState(state, "active", null, false, now);
            return;
        }
        AutomationResourceBindingEntity soilBinding = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_SOIL_MOISTURE_SENSOR);
        SensorValue moisture = readSensorValue(soilBinding, catalog);
        if (moisture == null || moisture.value() == null || isStale(moisture.ts(), now)) {
            markState(state, "stale", "Нет актуальной влажности почвы", false, now);
            return;
        }

        double threshold = number(cfg.get("soil_threshold_percent"), 40.0);
        int maxIntervalHours = integer(cfg.get("max_interval_hours"), 48);
        int runSeconds = Math.max(1, integer(cfg.get("run_seconds"), 30));
        int minIntervalHours = integer(cfg.get("min_interval_hours"), 6);
        int dailyMaxSeconds = Math.max(1, integer(cfg.get("daily_max_seconds"), 1200));
        int requestedRunSeconds = untilDrain ? untilDrainMaxRunSeconds(cfg) : runSeconds;
        PumpSessionData.View lastSession = pumpFacade.lastCompletedSessionForBox(box.getId());
        LocalDateTime lastFinishedAt = lastSession != null ? lastSession.finishedAt() : null;
        boolean tooDry = moisture.value() <= threshold;
        boolean intervalElapsed = lastFinishedAt == null || lastFinishedAt.isBefore(now.minusHours(maxIntervalHours));
        if (!tooDry && !intervalElapsed) {
            markState(state, "active", null, false, now);
            return;
        }
        if (lastFinishedAt != null && lastFinishedAt.isAfter(now.minusHours(minIntervalHours))) {
            logAction(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_WATERING, null,
                    "SKIP", "Минимальный интервал между поливами", "skipped", null, now);
            markState(state, "limited", "Минимальный интервал между поливами", false, now);
            return;
        }
        long usedToday = pumpFacade.boxStatistics(
                box.getId(),
                "day",
                1,
                null,
                timezone
        ).activeDurationS();
        if (usedToday + requestedRunSeconds > dailyMaxSeconds) {
            logAction(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_WATERING, null,
                    "SKIP", "Дневной лимит полива", "skipped", null, now);
            markState(state, "limited", "Дневной лимит полива", false, now);
            return;
        }

        String reason = "Влажность " + moisture.value() + "%";
        startAutomationWatering(box, state, cfg, pumpBinding, reason, untilDrain, requestedRunSeconds, now, topology);
    }

    private boolean startAutomationWatering(
            AutomationBoxEntity box,
            AutomationScenarioStateEntity state,
            Map<String, Object> cfg,
            AutomationResourceBindingEntity pumpBinding,
            String reason,
            boolean untilDrain,
            int requestedRunSeconds,
            LocalDateTime now,
            WateringTopology topology
    ) {
        try {
            if (isZigbeeWatering(pumpBinding) && resourceRepository.lockById(pumpBinding.getId()).isEmpty()) {
                markState(state, "waiting", "Исполнитель полива переназначен", false, now);
                return false;
            }
            PumpSessionData.Start request = new PumpSessionData.Start(
                    pumpBinding.getNativePumpId(),
                    PumpSessionData.SOURCE_AUTOMATION,
                    untilDrain ? PumpSessionData.MODE_UNTIL_LEAK : PumpSessionData.MODE_TIMED,
                    untilDrain ? null : requestedRunSeconds,
                    untilDrain ? requestedRunSeconds : null,
                    pulseEnabled(cfg),
                    pulseRunSeconds(cfg),
                    pulsePauseSeconds(cfg),
                    wateringTargets(pumpBinding, topology),
                    null,
                    null
            );
            if (isZigbeeWatering(pumpBinding)) request = request.withZigbeeTarget(zigbeeWateringTarget(pumpBinding));
            if (cfg.get("execution_key") instanceof String key) request = request.withExecutionKey(key);
            var started = pumpFacade.startSession(request, SYSTEM_ADMIN);
            if (request.executionKey() != null && PumpSessionData.STATUS_TERMINAL.equals(started.status())) {
                markState(state, "waiting", "Этот план уже исполнен; повторного запуска нет", false, now);
                return true;
            }
            logAction(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_WATERING, pumpBinding,
                    "PUMP_START", reason, "published", requestedRunSeconds, now);
            state.setLastActionAt(now);
            markState(state, "active", null, false, now);
            return true;
        } catch (RuntimeException ex) {
            logAction(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_WATERING, pumpBinding,
                    "PUMP_START", ex.getMessage(), "error", requestedRunSeconds, now);
            markState(state, "error", ex.getMessage(), false, now);
            return false;
        }
    }

    private void evaluatePlannedWatering(AutomationBoxEntity box, AutomationScenarioConfigEntity config,
            AutomationScenarioStateEntity state, Catalog catalog, LocalDateTime now, String timezone) {
        WateringPlanData.Plan plan = calculateWateringPlan(box, config, catalog, now, timezone);
        Map<String, Object> runtime = runtimeMap(state);
        runtime.put("watering_plan", objectMapper.convertValue(plan, MAP_TYPE));
        state.setRuntimeJson(writeJson(runtime));
        markState(state, !plan.enabled() ? "disabled" : plan.observeOnly() ? "observing" : plan.status(),
                String.join(" · ", plan.reasons()), false, now);
        if (!plan.due()) return;
        var cut=execution.latestTransfer(box.getRoomId());
        if (cut!=null && plan.plannedAt()!=null && !plan.plannedAt().toInstant(ZoneOffset.UTC).isAfter(cut)) return;
        Map<String, Object> cfg = new LinkedHashMap<>(configMap(config, AutomationData.SCENARIO_WATERING));
        cfg.put("execution_key", plan.executionKey());
        var binding = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_WATER_PUMP);
        if (startAutomationWatering(box, state, cfg, binding, String.join(" · ", plan.reasons()), false,
                plan.runSeconds(), now, buildWateringTopology(catalog))) {
            runtime.put("watering_consumed_key", plan.executionKey());
            state.setRuntimeJson(writeJson(runtime));
        }
    }

    private WateringPlanData.Plan calculateWateringPlan(AutomationBoxEntity box, AutomationScenarioConfigEntity config,
            Catalog catalog, LocalDateTime now, String timezone) {
        Map<String, Object> cfg = configMap(config, AutomationData.SCENARIO_WATERING);
        var binding = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_WATER_PUMP);
        var pump = resolveResourceStatus(binding, catalog);
        String equipmentIssue = !pump.ready() ? "Нужен насос или клапан с проверенным таймером"
                : pump.connectionWarning() || isStale(pump.ts(), now) ? "Исполнитель полива не подтверждает связь" : null;
        var soil = resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_SOIL_MOISTURE_SENSOR);
        List<WateringPlanData.Point> history = new ArrayList<>();
        Integer ownerId = box.getRoom().getUserId();
        var owner = new AuthenticatedUser(ownerId, userFacade.getDemoOwnerIds().contains(ownerId) ? "demo" : "user");
        if (!"schedule".equals(cfg.get("trigger_mode")) && soil != null) {
            var soilStatus = resolveResourceStatus(soil, catalog);
            if (soilStatus.connectionWarning() || isStale(soilStatus.ts(), now)) equipmentIssue = "Датчик почвы не подтверждает свежие показания";
            if (AutomationData.SOURCE_NATIVE_SENSOR.equals(soil.getSourceType())) {
                history.addAll(sensorFacade.getHistory(soil.getNativeSensorId(), wateringPlanSettings.historyHours(), owner).stream()
                        .map(p -> new WateringPlanData.Point(p.ts(), p.value())).toList());
            } else if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(soil.getSourceType())) {
                var device = findZigbeeDevice(soil, catalog);
                if (device != null) history.addAll(zigbeeFacade.getHistory(owner, device.coordinatorId(), soil.getZigbeeIeeeAddress(),
                        soil.getZigbeeProperty(), wateringPlanSettings.historyHours()).stream()
                        .map(p -> new WateringPlanData.Point(p.ts(), p.value())).toList());
            }
        }
        var previous = stateRepository.findByScopeTypeAndScopeIdAndScenarioType(AutomationData.SCOPE_BOX, box.getId(), AutomationData.SCENARIO_WATERING).orElse(null);
        String consumed = blankToNull(String.valueOf(runtimeMap(previous).getOrDefault("watering_consumed_key", "")));
        WeatherForecastData.Input weather = null;
        if (Boolean.TRUE.equals(cfg.get("weather_enabled")) && "outdoors".equals(cfg.get("rain_exposure"))) {
            var location = weatherLocation(box.getRoom());
            String fingerprint;
            try {
                fingerprint = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                        .digest((config.getConfigJson() + "|" + config.getUpdatedAt() + "|" + timezone + "|" + location
                                + "|" + soilBindingKey(soil) + "|" + (binding == null ? null : binding.getId()))
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            } catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
            WeatherForecastData.Pending pending = null;
            Object saved = runtimeMap(previous).get("watering_plan");
            if (saved != null) {
                var prior = objectMapper.convertValue(saved, WateringPlanData.Plan.class);
                if (prior.weather() != null) pending = prior.weather().pending();
            }
            var forecast = owner.isDemo() ? demos.getObject().weatherForecast(owner, now) : weatherForecast.forecast(location, now);
            weather = new WeatherForecastData.Input(forecast, pending, fingerprint);
        }
        return wateringPlans.evaluate(box.getId(), cfg, now, timezone, config.isEnabled() && box.isEnabled() && box.getRoom().isEnabled(),
                equipmentIssue, soilBindingKey(soil), history, pumpFacade.lastCompletedSessionForBox(box.getId()),
                pumpFacade.boxStatistics(box.getId(), "day", 1, null, timezone).activeDurationS(),
                binding != null && currentWatering(binding) != null, consumed, weather);
    }

    private String soilBindingKey(AutomationResourceBindingEntity binding) {
        if (binding == null) return null;
        return binding.getScopeId() + ":" + binding.getSourceType() + ":" + binding.getNativeSensorId() + ":"
                + binding.getZigbeeCoordinatorId() + ":" + binding.getZigbeeIeeeAddress() + ":" + binding.getZigbeeProperty();
    }

    private void lockControlOwner(Integer owner) {
        if (userFacade.isDemoOwner(owner)) userFacade.lockDemoOwner(owner); else userFacade.lockAccount(owner);
    }

    private boolean sendSwitchIfNeeded(
            AutomationResourceBindingEntity binding,
            boolean on,
            Catalog catalog,
            String scenarioType,
            String scopeType,
            Integer scopeId,
            String reason,
            LocalDateTime now,
            Integer durationS
    ) {
        if (binding == null) {
            return false;
        }
        String desired = on ? defaultOnValue(binding.getOnValue()) : defaultOffValue(binding.getOffValue());
        try {
            Integer owner = AutomationData.SCOPE_ROOM.equals(scopeType) ? roomRepository.findById(scopeId).orElseThrow().getUserId()
                    : boxRepository.findById(scopeId).orElseThrow().getRoom().getUserId();
            var user = new AuthenticatedUser(owner, userFacade.isDemoOwner(owner) ? "demo" : "user");
            var config = configFor(scopeType, scopeId, scenarioType);
            controls.scenario(binding.getId(), user, scopeType + ":" + scopeId + ":" + scenarioType,
                    scenarioType, reason, desired, controls.scenarioFingerprint(config));
            return true;
        } catch (RuntimeException ex) {
            logAction(scopeType, scopeId, scenarioType, binding,
                    switchAction(binding.getRole(), on), ex.getMessage(), "error", durationS, now);
            return false;
        }
    }

    private String switchAction(String role, boolean on) {
        String prefix = switch (role) {
            case AutomationData.ROLE_AC_SWITCH -> "AC";
            case AutomationData.ROLE_EXHAUST_SWITCH -> "EXHAUST";
            case AutomationData.ROLE_LIGHT_SWITCH -> "LIGHT";
            default -> "SWITCH";
        };
        return prefix + "_" + (on ? "ON" : "OFF");
    }

    private void markState(
            AutomationScenarioStateEntity state,
            String status,
            String reason,
            boolean acRequestActive,
            LocalDateTime now
    ) {
        state.setStatus(status);
        state.setUnavailableReason(reason);
        state.setAcRequestActive(acRequestActive);
        state.setLastEvaluatedAt(now);
        state.setUpdatedAt(now);
        stateRepository.save(state);
    }

    private void logAction(
            String scopeType,
            Integer scopeId,
            String scenarioType,
            AutomationResourceBindingEntity binding,
            String action,
            String reason,
            String result,
            Integer durationS,
            LocalDateTime now
    ) {
        actionLogRepository.save(AutomationActionLogEntity.create(
                scopeType,
                scopeId,
                scenarioType,
                binding,
                action,
                reason,
                result,
                durationS,
                now
        ));
    }

    private AutomationData.Room toRoomData(
            AutomationRoomEntity room,
            List<AutomationData.Box> boxes,
            Map<String, List<AutomationResourceBindingEntity>> resources,
            Map<String, List<AutomationScenarioConfigEntity>> configs,
            Map<String, List<AutomationScenarioStateEntity>> states,
            Catalog catalog
    ) {
        return new AutomationData.Room(
                room.getId(),
                room.getName(),
                room.isEnabled(),
                resources.getOrDefault(key(AutomationData.SCOPE_ROOM, room.getId()), List.of()).stream()
                        .map(binding -> toBindingData(binding, catalog))
                        .toList(),
                scenarioData(
                        AutomationData.SCOPE_ROOM,
                        room.getId(),
                        ROOM_SCENARIOS,
                        configs.getOrDefault(key(AutomationData.SCOPE_ROOM, room.getId()), List.of()),
                        catalog,
                        room.getId()
                ),
                states.getOrDefault(key(AutomationData.SCOPE_ROOM, room.getId()), List.of()).stream()
                        .map(this::toStateData)
                        .toList(),
                boxes,
                actionLogRepository.findTop10ByScopeTypeAndScopeIdOrderByCreatedAtDesc(AutomationData.SCOPE_ROOM, room.getId())
                        .stream().map(this::toActionLogData).toList(),
                room.getCreatedAt(),
                room.getUpdatedAt()
        );
    }

    private AutomationData.Box toBoxData(
            AutomationBoxEntity box,
            Map<Integer, List<AutomationBoxPlantEntity>> plantsByBox,
            Map<String, List<AutomationResourceBindingEntity>> resources,
            Map<String, List<AutomationScenarioConfigEntity>> configs,
            Map<String, List<AutomationScenarioStateEntity>> states,
            Catalog catalog,
            Integer roomId
    ) {
        Map<String, AutomationData.Readiness> readiness = new LinkedHashMap<>();
        readiness.put(AutomationData.SCENARIO_BOX_CLIMATE, boxClimateReadiness(box.getId(), catalog));
        readiness.put(AutomationData.SCENARIO_LIGHT_SCHEDULE, lightReadiness(box.getId(), catalog));
        readiness.put(AutomationData.SCENARIO_WATERING, wateringReadiness(box.getId(), catalog));
        return new AutomationData.Box(
                box.getId(),
                box.getRoomId(),
                box.getName(),
                box.isEnabled(),
                plantsByBox.getOrDefault(box.getId(), List.of()).stream()
                        .map(binding -> toBoxPlantData(binding, catalog.plantsById.get(binding.getPlantId())))
                        .filter(Objects::nonNull)
                        .toList(),
                resources.getOrDefault(key(AutomationData.SCOPE_BOX, box.getId()), List.of()).stream()
                        .map(binding -> toBindingData(binding, catalog))
                        .toList(),
                scenarioData(
                        AutomationData.SCOPE_BOX,
                        box.getId(),
                        BOX_SCENARIOS,
                        configs.getOrDefault(key(AutomationData.SCOPE_BOX, box.getId()), List.of()),
                        catalog,
                        roomId
                ),
                states.getOrDefault(key(AutomationData.SCOPE_BOX, box.getId()), List.of()).stream()
                        .map(this::toStateData)
                        .toList(),
                actionLogRepository.findTop10ByScopeTypeAndScopeIdOrderByCreatedAtDesc(AutomationData.SCOPE_BOX, box.getId())
                        .stream().map(this::toActionLogData).toList(),
                readiness,
                box.getCreatedAt(),
                box.getUpdatedAt()
        );
    }

    private List<AutomationData.ScenarioConfig> scenarioData(
            String scopeType,
            Integer scopeId,
            List<String> scenarioTypes,
            List<AutomationScenarioConfigEntity> configs,
            Catalog catalog,
            Integer roomId
    ) {
        Map<String, AutomationScenarioConfigEntity> byType = configs.stream()
                .collect(Collectors.toMap(AutomationScenarioConfigEntity::getScenarioType, Function.identity()));
        List<AutomationData.ScenarioConfig> result = new ArrayList<>();
        for (String scenarioType : scenarioTypes) {
            AutomationScenarioConfigEntity config = byType.get(scenarioType);
            result.add(new AutomationData.ScenarioConfig(
                    config != null ? config.getId() : null,
                    scopeType,
                    scopeId,
                    scenarioType,
                    config != null && config.isEnabled(),
                    config != null ? configMap(config, scenarioType) : defaultConfig(scenarioType),
                    readinessForScenario(scopeType, scopeId, scenarioType, roomId, catalog),
                    config != null ? config.getCreatedAt() : null,
                    config != null ? config.getUpdatedAt() : null
            ));
        }
        return result;
    }

    private AutomationData.ResourceBinding toBindingData(AutomationResourceBindingEntity binding, Catalog catalog) {
        ResourceStatus status = resolveResourceStatus(binding, catalog);
        ConnectionStatus connectionStatus = connectionStatus(binding, catalog, status, nowUtc());
        return new AutomationData.ResourceBinding(
                binding.getId(),
                binding.getScopeType(),
                binding.getScopeId(),
                binding.getRole(),
                binding.getSourceType(),
                binding.getNativeSensorId(),
                binding.getNativePumpId(),
                catalog.coordinatorPublicByInternal.get(binding.getZigbeeCoordinatorId()),
                binding.getZigbeeIeeeAddress(),
                binding.getZigbeeProperty(),
                binding.getCommandProperty(),
                binding.getOnValue(),
                binding.getOffValue(),
                status.value(),
                status.ts(),
                connectionStatus.status(),
                connectionStatus.message(),
                status.label(),
                status.ready(),
                status.reason()
        );
    }

    private AutomationData.ScenarioState toStateData(AutomationScenarioStateEntity state) {
        Map<String, Object> runtime = runtimeMap(state);
        return new AutomationData.ScenarioState(
                state.getId(),
                state.getScopeType(),
                state.getScopeId(),
                state.getScenarioType(),
                state.getStatus(),
                state.getUnavailableReason(),
                state.getLastEvaluatedAt(),
                state.getLastActionAt(),
                state.isAcRequestActive(),
                blankToNull(String.valueOf(runtime.getOrDefault(RUNTIME_AC_CONTROL_STATUS, ""))),
                parseDateTime(runtime.get(RUNTIME_AC_NEXT_TRANSITION_AT)),
                state.getManualPauseUntil(),
                runtime,
                state.getUpdatedAt()
        );
    }

    private AutomationData.ActionLog toActionLogData(AutomationActionLogEntity log) {
        return new AutomationData.ActionLog(
                log.getId(),
                log.getScopeType(),
                log.getScopeId(),
                log.getScenarioType(),
                log.getResourceBinding() != null ? log.getResourceBinding().getId() : null,
                log.getAction(),
                log.getReason(),
                log.getResult(),
                log.getDurationS(),
                log.getCreatedAt()
        );
    }

    private AutomationData.Readiness readinessForScenario(
            String scopeType,
            Integer scopeId,
            String scenarioType,
            Integer roomId,
            Catalog catalog
    ) {
        if (AutomationData.SCOPE_ROOM.equals(scopeType)) {
            return roomClimateReadiness(scopeId, boxRepository.findAllByRoom_IdOrderByNameAscIdAsc(scopeId), catalog);
        }
        return switch (scenarioType) {
            case AutomationData.SCENARIO_BOX_CLIMATE -> boxClimateReadiness(scopeId, catalog);
            case AutomationData.SCENARIO_LIGHT_SCHEDULE -> lightReadiness(scopeId, catalog);
            case AutomationData.SCENARIO_WATERING -> wateringReadiness(scopeId, catalog);
            default -> new AutomationData.Readiness(false, "neizvestnyj scenarij", List.of());
        };
    }

    private AutomationData.Readiness roomClimateReadiness(
            Integer roomId,
            List<AutomationBoxEntity> roomBoxes,
            Catalog catalog
    ) {
        List<String> roles = List.of(AutomationData.ROLE_AC_SWITCH);
        ResourceStatus ac = resolveResourceStatus(resource(AutomationData.SCOPE_ROOM, roomId, AutomationData.ROLE_AC_SWITCH), catalog);
        if (!ac.ready()) {
            return new AutomationData.Readiness(false, "Нужен кондиционер фермы", roles);
        }
        if (ac.connectionWarning()) {
            return new AutomationData.Readiness(false, "Кондиционер фермы не в сети", roles);
        }
        boolean hasBoxClimate = roomBoxes.stream()
                .anyMatch(box -> {
                    AutomationScenarioConfigEntity cfg = configFor(
                            AutomationData.SCOPE_BOX,
                            box.getId(),
                            AutomationData.SCENARIO_BOX_CLIMATE
                    );
                    return cfg != null && cfg.isEnabled();
                });
        if (!hasBoxClimate) {
            return new AutomationData.Readiness(false, "Нет включённых климатических сценариев теплиц", roles);
        }
        return new AutomationData.Readiness(true, null, roles);
    }

    private AutomationData.Readiness boxClimateReadiness(Integer boxId, Catalog catalog) {
        List<String> roles = List.of(AutomationData.ROLE_AIR_TEMPERATURE_SENSOR);
        ResourceStatus temperature = resolveResourceStatus(
                resource(AutomationData.SCOPE_BOX, boxId, AutomationData.ROLE_AIR_TEMPERATURE_SENSOR),
                catalog
        );
        var config = configFor(AutomationData.SCOPE_BOX, boxId, AutomationData.SCENARIO_BOX_CLIMATE);
        var exhaustMode = config == null ? null : configMap(config, AutomationData.SCENARIO_BOX_CLIMATE).get("exhaust_mode");
        boolean combined = AutomationData.EXHAUST_MODE_COMBINED.equals(exhaustMode);
        if ("humidity".equals(exhaustMode) || combined) {
            boolean humidity = resolveResourceStatus(resource(AutomationData.SCOPE_BOX, boxId, AutomationData.ROLE_AIR_HUMIDITY_SENSOR), catalog).ready();
            boolean exhaust = resolveResourceStatus(resource(AutomationData.SCOPE_BOX, boxId, AutomationData.ROLE_EXHAUST_SWITCH), catalog).ready();
            boolean inputReady = humidity || combined && temperature.ready();
            var fanRoles = combined ? List.of(AutomationData.ROLE_AIR_TEMPERATURE_SENSOR, AutomationData.ROLE_AIR_HUMIDITY_SENSOR, AutomationData.ROLE_EXHAUST_SWITCH)
                    : List.of(AutomationData.ROLE_AIR_HUMIDITY_SENSOR, AutomationData.ROLE_EXHAUST_SWITCH);
            String inputIssue = combined ? "Нужен датчик температуры или влажности воздуха" : "Нужен датчик влажности воздуха";
            var fan = new AutomationData.Readiness(inputReady && exhaust, !inputReady ? inputIssue : !exhaust ? "Нужен переключатель обдува" : null, fanRoles);
            var cooling = new AutomationData.Readiness(temperature.ready(), temperature.ready() ? null : "Нужен датчик температуры воздуха", roles);
            return new AutomationData.Readiness(fan.ready() || cooling.ready(), fan.ready() || cooling.ready() ? null : fan.reason(),
                    List.of(AutomationData.ROLE_AIR_HUMIDITY_SENSOR, AutomationData.ROLE_AIR_TEMPERATURE_SENSOR),
                    Map.of(AutomationData.ROLE_EXHAUST_SWITCH, fan, "COOLING_REQUEST", cooling));
        }
        if (!temperature.ready()) {
            return new AutomationData.Readiness(false, "Нужен датчик температуры воздуха", roles);
        }
        return new AutomationData.Readiness(true, null, roles);
    }

    private boolean canHandleCoolingLocally(Integer boxId, Catalog catalog) {
        ResourceStatus localAc = resolveResourceStatus(
                resource(AutomationData.SCOPE_BOX, boxId, AutomationData.ROLE_AC_SWITCH),
                catalog
        );
        return localAc.ready() && !localAc.connectionWarning();
    }

    private AutomationData.Readiness lightReadiness(Integer boxId, Catalog catalog) {
        List<String> roles = List.of(AutomationData.ROLE_LIGHT_SWITCH);
        ResourceStatus light = resolveResourceStatus(resource(AutomationData.SCOPE_BOX, boxId, AutomationData.ROLE_LIGHT_SWITCH), catalog);
        if (!light.ready()) {
            return new AutomationData.Readiness(false, "Нужен Zigbee-выключатель света", roles);
        }
        return new AutomationData.Readiness(true, null, roles);
    }

    private AutomationData.Readiness wateringReadiness(Integer boxId, Catalog catalog) {
        var cfg = configFor(AutomationData.SCOPE_BOX, boxId, AutomationData.SCENARIO_WATERING);
        if (cfg != null && wateringPlans.supports(configMap(cfg, AutomationData.SCENARIO_WATERING))) {
            var config = configMap(cfg, AutomationData.SCENARIO_WATERING);
            if (!Boolean.FALSE.equals(config.get("observe_only"))) return new AutomationData.Readiness(true, null, List.of());
            List<String> required = "schedule".equals(config.get("trigger_mode")) ? List.of(AutomationData.ROLE_WATER_PUMP)
                    : List.of(AutomationData.ROLE_SOIL_MOISTURE_SENSOR, AutomationData.ROLE_WATER_PUMP);
            for (String role : required) {
                var status = resolveResourceStatus(resource(AutomationData.SCOPE_BOX, boxId, role), catalog);
                if (!status.ready()) return new AutomationData.Readiness(false, status.reason(), required);
            }
            return new AutomationData.Readiness(true, null, required);
        }
        List<String> roles = List.of(AutomationData.ROLE_SOIL_MOISTURE_SENSOR, AutomationData.ROLE_WATER_PUMP);
        ResourceStatus soil = resolveResourceStatus(
                resource(AutomationData.SCOPE_BOX, boxId, AutomationData.ROLE_SOIL_MOISTURE_SENSOR),
                catalog
        );
        if (!soil.ready()) {
            return new AutomationData.Readiness(false, "Нужен датчик влажности почвы", roles);
        }
        ResourceStatus pump = resolveResourceStatus(resource(AutomationData.SCOPE_BOX, boxId, AutomationData.ROLE_WATER_PUMP), catalog);
        if (!pump.ready()) {
            return new AutomationData.Readiness(false, "Нужен насос или клапан с проверенным таймером", roles);
        }
        return new AutomationData.Readiness(true, null, roles);
    }

    private ResourceStatus resolveResourceStatus(AutomationResourceBindingEntity binding, Catalog catalog) {
        if (binding == null) {
            return ResourceStatus.notReady("resource ne privyazan");
        }
        if (AutomationData.SOURCE_NATIVE_SENSOR.equals(binding.getSourceType())) {
            AutomationData.NativeSensor sensor = catalog.sensorsById.get(binding.getNativeSensorId());
            if (sensor == null) {
                return ResourceStatus.notReady("Датчик GrowerHub не найден");
            }
            return new ResourceStatus(
                    true,
                    null,
                    sensor.lastValue(),
                    sensor.lastSeenAt(),
                    sensor.label(),
                    nativeSensorConnectionWarning(sensor)
            );
        }
        if (AutomationData.SOURCE_NATIVE_PUMP.equals(binding.getSourceType())) {
            AutomationData.NativePump pump = catalog.pumpsById.get(binding.getNativePumpId());
            if (pump == null) {
                return ResourceStatus.notReady("Насос GrowerHub не найден");
            }
            return new ResourceStatus(true, null, pump.isRunning(), pump.lastSeenAt(), pump.label(), false);
        }
        if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType())) {
            AutomationData.ZigbeeDevice device = findZigbeeDevice(binding, catalog);
            if (device == null) {
                return ResourceStatus.notReady("Устройство Zigbee не найдено");
            }
            if (isZigbeeWatering(binding)) {
                var capability = device.watering().stream().filter(c -> Objects.equals(c.property(), binding.getZigbeeProperty())).findFirst().orElse(null);
                if (capability == null || !capability.ready()) return ResourceStatus.notReady(capability != null ? capability.reason() : "Таймер клапана не проверен");
            }
            if (isSwitchRole(binding.getRole()) && device.watering().stream().anyMatch(c ->
                    Objects.equals(c.property(), defaultCommandProperty(binding.getRole(), binding.getCommandProperty())))) {
                return ResourceStatus.notReady("Назначьте клапан в слот полива");
            }
            Object value = readZigbeeFeatureValue(device, binding.getZigbeeProperty());
            LocalDateTime ts = device.lastStateAt();
            return new ResourceStatus(
                    true,
                    null,
                    value,
                    ts,
                    device.friendlyName(),
                    "offline".equalsIgnoreCase(device.availability())
            );
        }
        return ResourceStatus.notReady("neizvestnyj source_type");
    }

    private boolean nativeSensorConnectionWarning(AutomationData.NativeSensor sensor) {
        if (sensor == null || sensor.status() == null) {
            return false;
        }
        return "DISCONNECTED".equals(sensor.status()) || "ERROR".equals(sensor.status());
    }

    private SensorValue readSensorValue(AutomationResourceBindingEntity binding, Catalog catalog) {
        if (binding == null) {
            return null;
        }
        if (AutomationData.SOURCE_NATIVE_SENSOR.equals(binding.getSourceType())) {
            AutomationData.NativeSensor sensor = catalog.sensorsById.get(binding.getNativeSensorId());
            return sensor != null ? new SensorValue(sensor.lastValue(), sensor.lastTs()) : null;
        }
        if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType())) {
            AutomationData.ZigbeeDevice device = findZigbeeDevice(binding, catalog);
            Double value = asDouble(readZigbeeFeatureValue(device, binding.getZigbeeProperty()));
            return device != null ? new SensorValue(value, device.lastStateAt()) : null;
        }
        return null;
    }

    private Object readSwitchValue(AutomationResourceBindingEntity binding, Catalog catalog) {
        if (binding == null || !AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType())) {
            return null;
        }
        AutomationData.ZigbeeDevice device = findZigbeeDevice(binding, catalog);
        return readZigbeeFeatureValue(device, defaultCommandProperty(binding.getRole(), binding.getCommandProperty()));
    }

    private Object readZigbeeFeatureValue(AutomationData.ZigbeeDevice device, String property) {
        AutomationData.ZigbeeFeature feature = readZigbeeFeature(device, property);
        return feature != null ? feature.value() : null;
    }

    private AutomationData.ZigbeeFeature readZigbeeFeature(AutomationData.ZigbeeDevice device, String property) {
        if (device == null || property == null) {
            return null;
        }
        for (AutomationData.ZigbeeFeature feature : device.metrics()) {
            if (property.equals(feature.property())) {
                return feature;
            }
        }
        for (AutomationData.ZigbeeFeature feature : device.controls()) {
            if (property.equals(feature.property())) {
                return feature;
            }
        }
        return null;
    }

    private void validateResource(String role, AutomationData.ResourceBindingRequest item, Catalog catalog) {
        String sourceType = normalizeRequired(item.sourceType(), "source_type");
        if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(sourceType)) {
            requireZigbeeDeviceReference(catalog, item.zigbeeCoordinatorId(), item.zigbeeIeeeAddress());
        }
        if (AutomationData.ROLE_WATER_PUMP.equals(role)) {
            if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(sourceType)) {
                if (item.nativePumpId() != null || item.nativeSensorId() != null) {
                    throw new DomainException("bad_request", "Укажите один тип исполнителя полива");
                }
                var device = requireZigbeeDeviceReference(catalog, item.zigbeeCoordinatorId(), item.zigbeeIeeeAddress());
                String property = defaultCommandProperty(role, item.commandProperty());
                var capability = device.watering().stream().filter(c -> Objects.equals(c.property(), property)).findFirst().orElse(null);
                if (capability == null || !capability.ready() || !Objects.equals(property, item.zigbeeProperty())) {
                    throw new DomainException("bad_request", capability != null ? capability.reason() : "Для клапана не проверен локальный таймер");
                }
            } else if (!AutomationData.SOURCE_NATIVE_PUMP.equals(sourceType) || !catalog.pumpsById.containsKey(item.nativePumpId())) {
                throw new DomainException("bad_request", "Выберите насос GrowerHub или проверенный клапан Zigbee");
            }
            return;
        }
        if (isSwitchRole(role)) {
            if (!AutomationData.SOURCE_ZIGBEE_DEVICE.equals(sourceType)) {
                throw new DomainException("bad_request", role + " в первой версии должен быть Zigbee-переключателем");
            }
            String property = defaultCommandProperty(role, item.commandProperty());
            var device = requireZigbeeDeviceReference(catalog, item.zigbeeCoordinatorId(), item.zigbeeIeeeAddress());
            if (device.watering().stream().anyMatch(capability -> Objects.equals(property, capability.property()))) {
                throw new DomainException("bad_request", "Назначьте клапан в слот полива");
            }
            if (!zigbeeHasWritableProperty(
                    catalog,
                    item.zigbeeCoordinatorId(),
                    item.zigbeeIeeeAddress(),
                    property
            )) {
                throw new DomainException("bad_request", role + " должен иметь управляемое свойство " + property);
            }
            return;
        }
        if (AutomationData.ROLE_LEAK_SENSOR.equals(role)) {
            if (!AutomationData.SOURCE_ZIGBEE_DEVICE.equals(sourceType)) {
                throw new DomainException("bad_request", "LEAK_SENSOR должен быть Zigbee-датчиком");
            }
            String property = defaultProperty(role, item.zigbeeProperty());
            if (!zigbeeHasReadableProperty(
                    catalog,
                    item.zigbeeCoordinatorId(),
                    item.zigbeeIeeeAddress(),
                    property
            )) {
                throw new DomainException("bad_request", "LEAK_SENSOR должен иметь читаемое свойство " + property);
            }
            return;
        }
        if (AutomationData.ROLE_AIR_TEMPERATURE_SENSOR.equals(role)
                || AutomationData.ROLE_AIR_HUMIDITY_SENSOR.equals(role)
                || AutomationData.ROLE_SOIL_MOISTURE_SENSOR.equals(role)) {
            String expectedType = expectedNativeSensorType(role);
            if (AutomationData.SOURCE_NATIVE_SENSOR.equals(sourceType)) {
                AutomationData.NativeSensor sensor = catalog.sensorsById.get(item.nativeSensorId());
                if (sensor == null || !expectedType.equals(sensor.type())) {
                    throw new DomainException("bad_request", role + " должен ссылаться на датчик " + expectedType);
                }
                return;
            }
            if (AutomationData.SOURCE_ZIGBEE_DEVICE.equals(sourceType)) {
                String property = defaultProperty(role, item.zigbeeProperty());
                if (!zigbeeHasReadableProperty(
                        catalog,
                        item.zigbeeCoordinatorId(),
                        item.zigbeeIeeeAddress(),
                        property
                )) {
                    throw new DomainException("bad_request", role + " должен иметь читаемое свойство " + property);
                }
                return;
            }
        }
        throw new DomainException("bad_request", "Некорректная привязка ресурса");
    }

    private AutomationData.ZigbeeDevice requireZigbeeDeviceReference(
            Catalog catalog,
            UUID coordinatorId,
            String ieeeAddress
    ) {
        UUID resolvedCoordinatorId = resolveCoordinatorPublicId(catalog, coordinatorId);
        if (resolvedCoordinatorId == null
                || !catalog.coordinatorInternalByPublic.containsKey(resolvedCoordinatorId)) {
            throw new DomainException("not_found", "Устройство Zigbee не найдено");
        }
        AutomationData.ZigbeeDevice device = findZigbeeDevice(catalog, resolvedCoordinatorId, ieeeAddress);
        if (device == null) {
            throw new DomainException("not_found", "Устройство Zigbee не найдено");
        }
        return device;
    }

    private boolean zigbeeHasWritableProperty(
            Catalog catalog,
            UUID coordinatorId,
            String ieeeAddress,
            String property
    ) {
        AutomationData.ZigbeeDevice device = findZigbeeDevice(catalog, coordinatorId, ieeeAddress);
        if (device == null || property == null) {
            return false;
        }
        return device.controls().stream().anyMatch(feature -> property.equals(feature.property()));
    }

    private boolean zigbeeHasReadableProperty(
            Catalog catalog,
            UUID coordinatorId,
            String ieeeAddress,
            String property
    ) {
        AutomationData.ZigbeeDevice device = findZigbeeDevice(catalog, coordinatorId, ieeeAddress);
        if (device == null || property == null) {
            return false;
        }
        return device.metrics().stream().anyMatch(feature -> property.equals(feature.property()))
                || device.controls().stream().anyMatch(feature -> property.equals(feature.property()));
    }

    private AutomationData.ZigbeeDevice findZigbeeDevice(
            AutomationResourceBindingEntity binding,
            Catalog catalog
    ) {
        if (binding == null) {
            return null;
        }
        UUID coordinatorId = catalog.coordinatorPublicByInternal.get(binding.getZigbeeCoordinatorId());
        return findZigbeeDevice(catalog, coordinatorId, binding.getZigbeeIeeeAddress());
    }

    private AutomationData.ZigbeeDevice findZigbeeDevice(
            Catalog catalog,
            UUID coordinatorId,
            String ieeeAddress
    ) {
        UUID resolvedCoordinatorId = resolveCoordinatorPublicId(catalog, coordinatorId);
        String key = zigbeeKey(resolvedCoordinatorId, blankToNull(ieeeAddress));
        return key != null ? catalog.zigbeeByKey.get(key) : null;
    }

    private UUID resolveCoordinatorPublicId(Catalog catalog, UUID requestedCoordinatorId) {
        if (requestedCoordinatorId != null) {
            return requestedCoordinatorId;
        }
        if (catalog.coordinatorInternalByPublic.size() == 1) {
            return catalog.coordinatorInternalByPublic.keySet().iterator().next();
        }
        return null;
    }

    private String zigbeeKey(UUID coordinatorId, String ieeeAddress) {
        if (coordinatorId == null || ieeeAddress == null || ieeeAddress.isBlank()) {
            return null;
        }
        return coordinatorId + "|" + ieeeAddress;
    }

    private AutomationData.FarmsOverview buildFarmsOverview(AuthenticatedUser user) {
        Catalog catalog = buildOwnedCatalog(user);
        List<AutomationRoomEntity> farms = roomRepository.findAllByUserIdOrderByNameAscIdAsc(user.id());
        List<AutomationBoxEntity> greenhouses =
                boxRepository.findAllByRoom_UserIdOrderByNameAscIdAsc(user.id());
        Map<Integer, List<AutomationBoxEntity>> greenhousesByFarm = greenhouses.stream()
                .collect(Collectors.groupingBy(AutomationBoxEntity::getRoomId));
        Map<Integer, List<AutomationBoxPlantEntity>> plantsByGreenhouse = groupPlants(greenhouses);
        Map<String, List<AutomationResourceBindingEntity>> resources = groupResources(farms, greenhouses);
        Map<String, List<AutomationScenarioConfigEntity>> configs = groupConfigs(farms, greenhouses);
        Map<String, List<AutomationScenarioStateEntity>> states = groupStates(farms, greenhouses);
        AutomationData.Settings publicSettings = new AutomationData.Settings(
                userFacade.getTimezone(user.id()),
                settings.getStaleSensorMinutes(),
                settings.getManualOverrideMinutes(),
                settings.getResourceOfflineMinutes()
        );

        List<AutomationData.UserFarm> farmData = farms.stream()
                .map(farm -> toUserFarmData(
                        farm,
                        greenhousesByFarm.getOrDefault(farm.getId(), List.of()),
                        plantsByGreenhouse,
                        resources,
                        configs,
                        states,
                        catalog
                ))
                .toList();
        return new AutomationData.FarmsOverview(
                farmData,
                catalog.toData(),
                overviewActionLogsOwned(farms, greenhouses),
                publicSettings
        );
    }

    private AutomationData.UserFarm toUserFarmData(
            AutomationRoomEntity farm,
            List<AutomationBoxEntity> greenhouses,
            Map<Integer, List<AutomationBoxPlantEntity>> plantsByGreenhouse,
            Map<String, List<AutomationResourceBindingEntity>> resources,
            Map<String, List<AutomationScenarioConfigEntity>> configs,
            Map<String, List<AutomationScenarioStateEntity>> states,
            Catalog catalog
    ) {
        List<AutomationData.Greenhouse> greenhouseData = greenhouses.stream()
                .map(greenhouse -> {
                    AutomationData.Box box = toBoxData(
                            greenhouse,
                            plantsByGreenhouse,
                            resources,
                            configs,
                            states,
                            catalog,
                            farm.getId()
                    );
                    return new AutomationData.Greenhouse(
                            box.id(),
                            farm.getId(),
                            box.name(),
                            box.enabled(),
                            box.plants(),
                            box.resources(),
                            box.scenarios(),
                            box.states(),
                            box.readiness(),
                            box.lastActions(),
                            box.createdAt(),
                            box.updatedAt()
                    );
                })
                .toList();
        AutomationData.Room room = toRoomData(
                farm,
                List.of(),
                resources,
                configs,
                states,
                catalog
        );
        return new AutomationData.UserFarm(
                room.id(),
                room.name(),
                room.enabled(),
                weatherLocation(farm),
                room.resources(),
                room.scenarios(),
                room.states(),
                greenhouseData,
                room.lastActions(),
                room.createdAt(),
                room.updatedAt()
        );
    }

    private WeatherForecastData.Location weatherLocation(AutomationRoomEntity farm) {
        return farm.getWeatherLatitude() == null ? null : new WeatherForecastData.Location(
                farm.getWeatherLatitude(), farm.getWeatherLongitude(), farm.getWeatherLabel());
    }

    private AutomationData.FarmOverview buildFarmOverview(AuthenticatedUser user) {
        Catalog catalog = buildOwnedCatalog(user);
        List<AutomationRoomEntity> ownedFarms =
                roomRepository.findAllByUserIdOrderByNameAscIdAsc(user.id());
        AutomationData.Settings publicSettings = new AutomationData.Settings(
                userFacade.getTimezone(user.id()),
                settings.getStaleSensorMinutes(),
                settings.getManualOverrideMinutes(),
                settings.getResourceOfflineMinutes()
        );
        if (ownedFarms.isEmpty()) {
            return new AutomationData.FarmOverview(null, catalog.toData(), List.of(), publicSettings);
        }

        AutomationRoomEntity farm = ownedFarms.get(0);
        List<AutomationBoxEntity> boxes = boxRepository.findAllByRoom_UserIdOrderByNameAscIdAsc(user.id()).stream()
                .filter(box -> Objects.equals(box.getRoomId(), farm.getId()))
                .toList();
        Map<Integer, List<AutomationBoxPlantEntity>> plantsByBox = groupPlants(boxes);
        Map<String, List<AutomationResourceBindingEntity>> resources = groupResources(List.of(farm), boxes);
        Map<String, List<AutomationScenarioConfigEntity>> configs = groupConfigs(List.of(farm), boxes);
        Map<String, List<AutomationScenarioStateEntity>> states = groupStates(List.of(farm), boxes);

        List<AutomationData.Zone> zones = boxes.stream()
                .map(box -> toZoneData(
                    farm,
                    box,
                    plantsByBox,
                    resources,
                    configs,
                    states,
                    catalog
                ))
                .toList();
        AutomationData.Farm farmData = new AutomationData.Farm(
                farm.getId(),
                farm.getName(),
                zones,
                farm.getCreatedAt(),
                farm.getUpdatedAt()
        );
        return new AutomationData.FarmOverview(
                farmData,
                catalog.toData(),
                overviewActionLogsOwned(List.of(farm), boxes),
                publicSettings
        );
    }

    private AutomationData.Zone toZoneData(
            AutomationRoomEntity room,
            AutomationBoxEntity box,
            Map<Integer, List<AutomationBoxPlantEntity>> plantsByBox,
            Map<String, List<AutomationResourceBindingEntity>> resources,
            Map<String, List<AutomationScenarioConfigEntity>> configs,
            Map<String, List<AutomationScenarioStateEntity>> states,
            Catalog catalog
    ) {
        AutomationData.Box boxData = toBoxData(
                box,
                plantsByBox,
                resources,
                configs,
                states,
                catalog,
                room.getId()
        );
        List<AutomationData.ResourceBinding> slots = new ArrayList<>(boxData.resources());
        slots.sort((left, right) -> Integer.compare(
                GREENHOUSE_ROLES.indexOf(left.role()),
                GREENHOUSE_ROLES.indexOf(right.role())
        ));

        List<AutomationData.ScenarioState> publicStates = new ArrayList<>(boxData.states());
        states.getOrDefault(key(AutomationData.SCOPE_ROOM, room.getId()), List.of()).stream()
                .map(this::toStateData)
                .forEach(publicStates::add);

        List<AutomationData.ActionLog> actions = new ArrayList<>(boxData.lastActions());
        actionLogRepository.findTop10ByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                        AutomationData.SCOPE_ROOM,
                        room.getId()
                ).stream()
                .map(this::toActionLogData)
                .forEach(actions::add);
        actions = actions.stream()
                .sorted((left, right) -> right.createdAt().compareTo(left.createdAt()))
                .limit(10)
                .toList();

        return new AutomationData.Zone(
                box.getId(),
                box.getName(),
                box.isEnabled(),
                boxData.plants(),
                slots,
                boxData.scenarios(),
                publicStates,
                boxData.readiness(),
                actions,
                box.getCreatedAt(),
                box.getUpdatedAt()
        );
    }

    private List<AutomationData.ActionLog> overviewActionLogsOwned(
            List<AutomationRoomEntity> rooms,
            List<AutomationBoxEntity> boxes
    ) {
        List<AutomationActionLogEntity> logs = new ArrayList<>();
        for (AutomationRoomEntity room : rooms) {
            logs.addAll(actionLogRepository.findTop10ByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    AutomationData.SCOPE_ROOM,
                    room.getId()
            ));
        }
        for (AutomationBoxEntity box : boxes) {
            logs.addAll(actionLogRepository.findTop10ByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    AutomationData.SCOPE_BOX,
                    box.getId()
            ));
        }
        return logs.stream()
                .sorted((left, right) -> right.getCreatedAt().compareTo(left.getCreatedAt()))
                .limit(20)
                .map(this::toActionLogData)
                .toList();
    }

    private AutomationRoomEntity requireLegacyFarm(AuthenticatedUser user) {
        requireAuthenticated(user);
        return roomRepository.findAllByUserIdOrderByNameAscIdAsc(user.id()).stream()
                .findFirst()
                .orElseThrow(() -> new DomainException("not_found", "Ферма не найдена"));
    }

    private AutomationRoomEntity requireOwnedFarm(AuthenticatedUser user, Integer farmId) {
        requireAuthenticated(user);
        if (farmId == null) {
            throw new DomainException("bad_request", "Поле farm_id обязательно");
        }
        return roomRepository.findByIdAndUserId(farmId, user.id())
                .orElseThrow(() -> new DomainException("not_found", "Ферма не найдена"));
    }

    private AutomationBoxEntity requireOwnedGreenhouse(AuthenticatedUser user, Integer greenhouseId) {
        requireAuthenticated(user);
        if (greenhouseId == null) {
            throw new DomainException("bad_request", "Поле greenhouse_id обязательно");
        }
        return boxRepository.findByIdAndRoom_UserId(greenhouseId, user.id())
                .orElseThrow(() -> new DomainException("not_found", "Теплица не найдена"));
    }

    private AutomationBoxEntity requireLegacyZone(AuthenticatedUser user, Integer zoneId) {
        AutomationBoxEntity greenhouse = requireOwnedGreenhouse(user, zoneId);
        AutomationRoomEntity farm = requireLegacyFarm(user);
        if (!Objects.equals(greenhouse.getRoomId(), farm.getId())) {
            throw new DomainException("not_found", "Зона не найдена");
        }
        return greenhouse;
    }

    private Integer resourceOwnerId(AutomationResourceBindingEntity binding) {
        if (AutomationData.SCOPE_ROOM.equals(binding.getScopeType())) {
            return requireRoom(binding.getScopeId()).getUserId();
        }
        if (AutomationData.SCOPE_BOX.equals(binding.getScopeType())) {
            return requireBox(binding.getScopeId()).getRoom().getUserId();
        }
        throw new DomainException("not_found", "Ресурс не найден");
    }

    private void validateSlotRoles(
            List<AutomationData.ResourceBindingRequest> slots,
            List<String> allowedRoles,
            String scopeLabel
    ) {
        Set<String> roles = new HashSet<>();
        for (AutomationData.ResourceBindingRequest slot : slots) {
            if (slot == null) {
                throw new DomainException("bad_request", "Список slots не должен содержать null");
            }
            String role = normalizeRequired(slot.role(), "role");
            if (!allowedRoles.contains(role)) {
                throw new DomainException("bad_request", "Роль недоступна для " + scopeLabel);
            }
            if (!roles.add(role)) {
                throw new DomainException("bad_request", "Роль слота должна быть уникальной");
            }
        }
    }

    private void reassignConflictingSlots(
            AuthenticatedUser user,
            AutomationRoomEntity targetRoom,
            AutomationBoxEntity targetBox,
            List<AutomationData.ResourceBindingRequest> slots,
            boolean reassign
    ) {
        Catalog catalog = buildOwnedCatalog(user);
        Map<String, AutomationData.ResourceBindingRequest> requestedByKey = new LinkedHashMap<>();
        for (AutomationData.ResourceBindingRequest slot : slots) {
            String resourceKey = physicalResourceKey(slot, catalog);
            if (resourceKey == null) {
                continue;
            }
            if (requestedByKey.putIfAbsent(resourceKey, slot) != null) {
                throw new DomainException("bad_request", "Один физический канал нельзя назначить в несколько слотов");
            }
        }
        if (requestedByKey.isEmpty()) {
            return;
        }

        List<AutomationRoomEntity> rooms = roomRepository.findAllByUserIdOrderByNameAscIdAsc(user.id());
        List<AutomationBoxEntity> boxes = boxRepository.findAllByRoom_UserIdOrderByNameAscIdAsc(user.id());
        Map<Integer, AutomationRoomEntity> roomsById = rooms.stream()
                .collect(Collectors.toMap(AutomationRoomEntity::getId, Function.identity()));
        Map<Integer, AutomationRoomEntity> roomsByBoxId = boxes.stream()
                .collect(Collectors.toMap(
                        AutomationBoxEntity::getId,
                        box -> roomsById.get(box.getRoomId())
                ));
        Map<Integer, AutomationBoxEntity> boxesById = boxes.stream()
                .collect(Collectors.toMap(AutomationBoxEntity::getId, Function.identity()));
        List<AutomationResourceBindingEntity> existing = new ArrayList<>();
        List<Integer> roomIds = rooms.stream().map(AutomationRoomEntity::getId).toList();
        List<Integer> boxIds = boxes.stream().map(AutomationBoxEntity::getId).toList();
        if (!roomIds.isEmpty()) {
            existing.addAll(resourceRepository.findAllByScopeTypeAndScopeIdInOrderByIdAsc(
                    AutomationData.SCOPE_ROOM,
                    roomIds
            ));
        }
        if (!boxIds.isEmpty()) {
            existing.addAll(resourceRepository.findAllByScopeTypeAndScopeIdInOrderByIdAsc(
                    AutomationData.SCOPE_BOX,
                    boxIds
            ));
        }

        List<AutomationResourceBindingEntity> conflicts = new ArrayList<>();
        for (AutomationResourceBindingEntity binding : existing) {
            boolean targetBinding = AutomationData.SCOPE_ROOM.equals(binding.getScopeType())
                    ? targetRoom != null && Objects.equals(binding.getScopeId(), targetRoom.getId())
                    : targetBox != null && Objects.equals(binding.getScopeId(), targetBox.getId());
            if (targetBinding) {
                continue;
            }
            String resourceKey = physicalResourceKey(binding, catalog);
            if (resourceKey != null && requestedByKey.containsKey(resourceKey)) {
                conflicts.add(binding);
            }
        }
        if (conflicts.isEmpty()) {
            return;
        }
        if (!reassign) {
            AutomationResourceBindingEntity conflict = conflicts.get(0);
            AutomationRoomEntity originFarm = AutomationData.SCOPE_ROOM.equals(conflict.getScopeType())
                    ? roomsById.get(conflict.getScopeId())
                    : roomsByBoxId.get(conflict.getScopeId());
            AutomationBoxEntity originGreenhouse = AutomationData.SCOPE_BOX.equals(conflict.getScopeType())
                    ? boxesById.get(conflict.getScopeId())
                    : null;
            String scopeName = originGreenhouse != null
                    ? originGreenhouse.getName()
                    : originFarm != null ? originFarm.getName() : "другое место";
            throw new DomainException(
                    "conflict",
                    "Ресурс уже назначен слоту " + conflict.getRole() + " в «" + scopeName + "»"
            );
        }
        conflicts.forEach(this::requireWateringIdle);
        Set<Integer> affectedPumps = conflicts.stream()
                .map(AutomationResourceBindingEntity::getNativePumpId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        conflicts.forEach(binding -> configRepository.deleteAllByScopeTypeAndScopeId("RESOURCE", binding.getId()));
        resourceRepository.deleteAll(conflicts);
        resourceRepository.flush();
        affectedPumps.forEach(this::syncAutomationPump);
    }

    private String physicalResourceKey(
            AutomationData.ResourceBindingRequest request,
            Catalog catalog
    ) {
        String sourceType = normalizeRequired(request.sourceType(), "source_type");
        if (AutomationData.SOURCE_NATIVE_SENSOR.equals(sourceType)) {
            return request.nativeSensorId() != null ? "sensor:" + request.nativeSensorId() : null;
        }
        if (AutomationData.SOURCE_NATIVE_PUMP.equals(sourceType)) {
            return request.nativePumpId() != null ? "pump:" + request.nativePumpId() : null;
        }
        if (!AutomationData.SOURCE_ZIGBEE_DEVICE.equals(sourceType)) {
            return null;
        }
        UUID coordinatorId = resolveCoordinatorPublicId(catalog, request.zigbeeCoordinatorId());
        String ieee = blankToNull(request.zigbeeIeeeAddress());
        String property = isSwitchRole(request.role())
                ? defaultCommandProperty(request.role(), request.commandProperty())
                : defaultProperty(request.role(), request.zigbeeProperty());
        if (coordinatorId == null || ieee == null || property == null) {
            return null;
        }
        return "zigbee:" + coordinatorId + ":" + ieee.toLowerCase(Locale.ROOT) + ":" + property;
    }

    private String physicalResourceKey(
            AutomationResourceBindingEntity binding,
            Catalog catalog
    ) {
        if (AutomationData.SOURCE_NATIVE_SENSOR.equals(binding.getSourceType())) {
            return binding.getNativeSensorId() != null ? "sensor:" + binding.getNativeSensorId() : null;
        }
        if (AutomationData.SOURCE_NATIVE_PUMP.equals(binding.getSourceType())) {
            return binding.getNativePumpId() != null ? "pump:" + binding.getNativePumpId() : null;
        }
        if (!AutomationData.SOURCE_ZIGBEE_DEVICE.equals(binding.getSourceType())) {
            return null;
        }
        UUID coordinatorId = catalog.coordinatorPublicByInternal.get(binding.getZigbeeCoordinatorId());
        String ieee = blankToNull(binding.getZigbeeIeeeAddress());
        String property = isSwitchRole(binding.getRole())
                ? defaultCommandProperty(binding.getRole(), binding.getCommandProperty())
                : defaultProperty(binding.getRole(), binding.getZigbeeProperty());
        if (coordinatorId == null || ieee == null || property == null) {
            return null;
        }
        return "zigbee:" + coordinatorId + ":" + ieee.toLowerCase(Locale.ROOT) + ":" + property;
    }

    private void replaceZonePlants(
            AuthenticatedUser user,
            AutomationBoxEntity targetBox,
            AutomationData.SavePlantsRequest request
    ) {
        List<AutomationData.BoxPlantRequest> items = boxPlantRequests(request);
        List<Integer> plantIds = items.stream().map(AutomationData.BoxPlantRequest::plantId).toList();
        if (plantIds.stream().anyMatch(Objects::isNull)) {
            throw new DomainException("bad_request", "Поле plant_id обязательно");
        }
        if (new HashSet<>(plantIds).size() != plantIds.size()) {
            throw new DomainException("bad_request", "Значения plant_ids должны быть уникальными");
        }
        items.forEach(item -> {
            plantFacade.requireOwnedPlantInfo(item.plantId(), user);
            if (item.rateMlPerHour() != null && item.rateMlPerHour() <= 0) {
                throw new DomainException("bad_request", "Поле rate_ml_per_hour должно быть больше нуля");
            }
        });

        Map<Integer, AutomationBoxPlantEntity> previousByPlant = boxPlantRepository
                .findAllByPlantIdIn(plantIds)
                .stream()
                .collect(Collectors.toMap(AutomationBoxPlantEntity::getPlantId, Function.identity()));
        Set<Integer> affectedPumps = new HashSet<>();
        for (AutomationBoxPlantEntity binding : previousByPlant.values()) {
            if (!Objects.equals(binding.getBoxId(), targetBox.getId())) {
                Integer pumpId = automationPumpId(binding.getBoxId());
                if (pumpId != null) {
                    affectedPumps.add(pumpId);
                }
                boxPlantRepository.delete(binding);
            }
        }
        Integer targetPumpId = automationPumpId(targetBox.getId());
        if (targetPumpId != null) {
            affectedPumps.add(targetPumpId);
        }
        boxPlantRepository.deleteAllByBox_Id(targetBox.getId());
        boxPlantRepository.flush();
        LocalDateTime now = nowUtc();
        List<AutomationBoxPlantEntity> rows = items.stream()
                .map(item -> {
                    AutomationBoxPlantEntity previous = previousByPlant.get(item.plantId());
                    Integer rate = item.rateMlPerHour() != null
                            ? item.rateMlPerHour()
                            : previous != null ? previous.getRateMlPerHour() : null;
                    return AutomationBoxPlantEntity.create(targetBox, item.plantId(), rate, now);
                })
                .toList();
        boxPlantRepository.saveAll(rows);
        boxPlantRepository.flush();
        affectedPumps.forEach(this::syncAutomationPump);
    }

    private void movePlantToZone(
            AuthenticatedUser user,
            Integer plantId,
            Integer zoneId,
            boolean validatePlant
    ) {
        if (validatePlant) {
            plantFacade.requireOwnedPlantInfo(plantId, user);
        }
        AutomationBoxPlantEntity previous = boxPlantRepository.findByPlantId(plantId).orElse(null);
        Integer previousPumpId = previous != null ? automationPumpId(previous.getBoxId()) : null;
        Integer rate = previous != null ? previous.getRateMlPerHour() : null;
        if (previous != null) {
            boxPlantRepository.delete(previous);
            boxPlantRepository.flush();
        }
        Integer nextPumpId = null;
        if (zoneId != null) {
            AutomationBoxEntity box = requireOwnedGreenhouse(user, zoneId);
            boxPlantRepository.save(AutomationBoxPlantEntity.create(box, plantId, rate, nowUtc()));
            boxPlantRepository.flush();
            nextPumpId = automationPumpId(box.getId());
        }
        syncAffectedPumps(previousPumpId, nextPumpId);
    }

    private void syncAffectedPumps(Integer... pumpIds) {
        Set<Integer> unique = java.util.Arrays.stream(pumpIds)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        unique.forEach(this::syncAutomationPump);
    }

    private void validatePublicScenarioReadiness(
            AutomationRoomEntity room,
            AutomationBoxEntity box,
            List<AutomationData.ScenarioConfigRequest> scenarios,
            Catalog catalog
    ) {
        Set<String> seen = new HashSet<>();
        for (AutomationData.ScenarioConfigRequest scenario : scenarios) {
            if (scenario == null) {
                throw new DomainException("bad_request", "Список scenarios не должен содержать null");
            }
            String scenarioType = normalizeRequired(scenario.scenarioType(), "scenario_type");
            if (!BOX_SCENARIOS.contains(scenarioType)) {
                throw new DomainException("bad_request", "Тип сценария недоступен для зоны");
            }
            if (!seen.add(scenarioType)) {
                throw new DomainException("bad_request", "Тип сценария должен быть уникальным");
            }
            if (!Boolean.TRUE.equals(scenario.enabled())) {
                continue;
            }
            AutomationData.Readiness readiness = readinessForScenario(
                    AutomationData.SCOPE_BOX,
                    box.getId(),
                    scenarioType,
                    room.getId(),
                    catalog
            );
            if (AutomationData.SCENARIO_WATERING.equals(scenarioType) && scenario.config() != null
                    && wateringPlans.supports(scenario.config())) {
                var candidate = mergeDefaults(scenarioType, scenario.config());
                if (!Boolean.FALSE.equals(candidate.get("observe_only"))) readiness = new AutomationData.Readiness(true, null, List.of());
                else {
                    var pump = resolveResourceStatus(resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_WATER_PUMP), catalog);
                    boolean soilReady = "schedule".equals(candidate.get("trigger_mode"))
                            || resolveResourceStatus(resource(AutomationData.SCOPE_BOX, box.getId(), AutomationData.ROLE_SOIL_MOISTURE_SENSOR), catalog).ready();
                    readiness = new AutomationData.Readiness(pump.ready() && soilReady,
                            !pump.ready() ? pump.reason() : !soilReady ? "Нужен датчик почвы" : null, List.of(AutomationData.ROLE_WATER_PUMP));
                }
            }
            if (!readiness.ready()) {
                throw new DomainException("conflict", readiness.reason());
            }
        }
    }

    private void synchronizeFarmClimateScenario(AutomationRoomEntity farm) {
        boolean enabled = boxRepository.findAllByRoom_IdOrderByNameAscIdAsc(farm.getId()).stream()
                .map(box -> configFor(
                        AutomationData.SCOPE_BOX,
                        box.getId(),
                        AutomationData.SCENARIO_BOX_CLIMATE
                ))
                .anyMatch(config -> config != null && config.isEnabled());
        LocalDateTime now = nowUtc();
        AutomationScenarioConfigEntity farmClimate = configFor(
                AutomationData.SCOPE_ROOM,
                farm.getId(),
                AutomationData.SCENARIO_ROOM_CLIMATE
        );
        if (farmClimate == null && !enabled) {
            return;
        }
        if (farmClimate == null) {
            farmClimate = AutomationScenarioConfigEntity.create(
                    AutomationData.SCOPE_ROOM,
                    farm.getId(),
                    AutomationData.SCENARIO_ROOM_CLIMATE,
                    now
            );
            farmClimate.setConfigJson(writeJson(defaultConfig(AutomationData.SCENARIO_ROOM_CLIMATE)));
        }
        farmClimate.setEnabled(enabled);
        farmClimate.setUpdatedAt(now);
        configRepository.save(farmClimate);
    }

    private Catalog buildCatalog() {
        return buildCatalog(null, true);
    }

    private Catalog buildCatalog(AuthenticatedUser user) {
        return buildCatalog(user, user == null || user.isAdmin());
    }

    private Catalog buildOwnedCatalog(AuthenticatedUser user) {
        return buildCatalog(user, false);
    }

    private Catalog buildCatalog(AuthenticatedUser user, boolean allData) {
        Set<Integer> demoOwners = allData ? userFacade.getDemoOwnerIds() : Set.of();
        List<AutomationData.Plant> plants = allData
                ? plantFacade.listAdminPlants(SYSTEM_ADMIN).stream().filter(plant -> !demoOwners.contains(plant.ownerId())).map(this::toPlantData).toList()
                : plantFacade.listPlants(user).stream().map(this::toPlantData).toList();
        Map<Integer, AutomationData.Plant> plantsById = plants.stream()
                .collect(Collectors.toMap(AutomationData.Plant::id, Function.identity()));

        List<AutomationData.NativeDevice> nativeDevices = new ArrayList<>();
        Map<Integer, AutomationData.NativeSensor> sensorsById = new HashMap<>();
        Map<Integer, AutomationData.NativePump> pumpsById = new HashMap<>();
        List<DeviceSummary> deviceSummaries = allData
                ? deviceFacade.listAdminDevices().stream().filter(device -> !demoOwners.contains(device.userId())).toList()
                : deviceFacade.listMyDevices(user.id());
        for (DeviceSummary summary : deviceSummaries) {
            DeviceShadowState shadow = deviceFacade.getShadowState(summary.deviceId());
            List<AutomationData.NativeSensor> sensors = sensorFacade.listByDeviceId(summary.id()).stream()
                    .map(sensor -> toNativeSensorData(sensor, summary))
                    .toList();
            sensors.forEach(sensor -> sensorsById.put(sensor.id(), sensor));
            List<AutomationData.NativePump> pumps = pumpFacade.listByDeviceId(summary.id(), shadow).stream()
                    .map(pump -> toNativePumpData(pump, summary))
                    .toList();
            pumps.forEach(pump -> pumpsById.put(pump.id(), pump));
            nativeDevices.add(new AutomationData.NativeDevice(
                    summary.id(),
                    summary.deviceId(),
                    summary.name(),
                    summary.isOnline(),
                    summary.lastSeen(),
                    sensors,
                    pumps
            ));
        }

        List<ZigbeeOwnedDeviceData> ownedZigbeeDevices = allData
                ? zigbeeFacade.getDevicesForAutomation()
                : zigbeeFacade.getDevicesForUser(user);
        List<AutomationData.ZigbeeDevice> zigbeeDevices = ownedZigbeeDevices.stream()
                .filter(item -> !item.device().coordinator())
                .map(this::toZigbeeDeviceData)
                .toList();
        Map<String, AutomationData.ZigbeeDevice> zigbeeByKey = zigbeeDevices.stream()
                .filter(item -> item.ieeeAddress() != null)
                .collect(Collectors.toMap(
                        item -> zigbeeKey(item.coordinatorId(), item.ieeeAddress()),
                        Function.identity(),
                        (left, right) -> left
                ));
        Map<Integer, UUID> coordinatorPublicByInternal = ownedZigbeeDevices.stream()
                .collect(Collectors.toMap(
                        ZigbeeOwnedDeviceData::coordinatorInternalId,
                        ZigbeeOwnedDeviceData::coordinatorId,
                        (left, right) -> left
                ));
        Map<UUID, Integer> coordinatorInternalByPublic = ownedZigbeeDevices.stream()
                .collect(Collectors.toMap(
                        ZigbeeOwnedDeviceData::coordinatorId,
                        ZigbeeOwnedDeviceData::coordinatorInternalId,
                        (left, right) -> left
                ));
        return new Catalog(
                plants,
                plantsById,
                nativeDevices,
                sensorsById,
                pumpsById,
                zigbeeDevices,
                zigbeeByKey,
                coordinatorPublicByInternal,
                coordinatorInternalByPublic
        );
    }

    private AutomationData.Plant toPlantData(AdminPlantInfo plant) {
        return new AutomationData.Plant(
                plant.id(),
                plant.name(),
                plant.ownerEmail(),
                plant.ownerUsername(),
                plant.ownerId()
        );
    }

    private AutomationData.Plant toPlantData(PlantInfo plant) {
        return new AutomationData.Plant(
                plant.id(),
                plant.name(),
                null,
                null,
                plant.userId()
        );
    }

    private AutomationData.BoxPlant toBoxPlantData(
            AutomationBoxPlantEntity binding,
            AutomationData.Plant plant
    ) {
        if (plant == null) {
            return null;
        }
        return new AutomationData.BoxPlant(
                plant.id(),
                plant.name(),
                plant.ownerEmail(),
                plant.ownerUsername(),
                plant.ownerId(),
                binding.getRateMlPerHour()
        );
    }

    private AutomationData.NativeSensor toNativeSensorData(SensorView sensor, DeviceSummary summary) {
        return new AutomationData.NativeSensor(
                sensor.id(),
                sensor.deviceId(),
                sensor.type() != null ? sensor.type().name() : null,
                sensor.channel(),
                sensor.label(),
                sensor.status() != null ? sensor.status().name() : null,
                sensor.lastValue(),
                sensor.lastTs(),
                summary != null ? summary.lastSeen() : null
        );
    }

    private AutomationData.NativePump toNativePumpData(PumpView pump, DeviceSummary summary) {
        return new AutomationData.NativePump(
                pump.id(),
                pump.deviceId(),
                pump.channel(),
                pump.label(),
                pump.isRunning(),
                summary.isOnline(),
                summary.lastSeen()
        );
    }

    private AutomationData.ZigbeeDevice toZigbeeDeviceData(ZigbeeOwnedDeviceData ownedDevice) {
        ZigbeeDeviceData device = ownedDevice.device();
        return new AutomationData.ZigbeeDevice(
                ownedDevice.coordinatorId(),
                ownedDevice.coordinatorName(),
                device.ieeeAddress(),
                device.friendlyName(),
                device.type(),
                device.imageUrl(),
                device.definition(),
                device.metrics().stream().map(this::toZigbeeFeatureData).toList(),
                device.controls().stream().map(this::toZigbeeFeatureData).toList(),
                device.availability(),
                device.lastStateAt(),
                device.watering(),
                zigbeeFacade.hasWaterMeter(ownedDevice.coordinatorInternalId(), device.definition())
        );
    }

    private AutomationData.ZigbeeFeature toZigbeeFeatureData(ZigbeeFeatureData feature) {
        return new AutomationData.ZigbeeFeature(
                feature.type(),
                feature.property(),
                feature.label() != null ? feature.label() : feature.name(),
                feature.unit(),
                feature.access(),
                feature.value(),
                feature.valueOn(),
                feature.valueOff()
        );
    }

    private void validateRoleForScope(String scopeType, String role) {
        if (AutomationData.SCOPE_ROOM.equals(scopeType)) {
            if (!AutomationData.ROLE_AC_SWITCH.equals(role)) {
                throw new DomainException("bad_request", "Эта роль недоступна для помещения");
            }
            return;
        }
        if (AutomationData.SCOPE_BOX.equals(scopeType)) {
            if (List.of(
                    AutomationData.ROLE_AC_SWITCH,
                    AutomationData.ROLE_AIR_TEMPERATURE_SENSOR,
                    AutomationData.ROLE_AIR_HUMIDITY_SENSOR,
                    AutomationData.ROLE_EXHAUST_SWITCH,
                    AutomationData.ROLE_LIGHT_SWITCH,
                    AutomationData.ROLE_LEAK_SENSOR,
                    AutomationData.ROLE_SOIL_MOISTURE_SENSOR,
                    AutomationData.ROLE_WATER_PUMP
            ).contains(role)) {
                return;
            }
        }
        throw new DomainException("bad_request", "Эта роль недоступна для выбранной области");
    }

    private boolean isSwitchRole(String role) {
        return AutomationData.ROLE_AC_SWITCH.equals(role)
                || AutomationData.ROLE_EXHAUST_SWITCH.equals(role)
                || AutomationData.ROLE_LIGHT_SWITCH.equals(role);
    }

    private WateringTopology buildWateringTopology(Catalog catalog) {
        return buildWateringTopology(catalog, null);
    }

    private WateringTopology buildOwnedWateringTopology(AuthenticatedUser user, Catalog catalog) {
        requireAuthenticated(user);
        return buildWateringTopology(catalog, user.id());
    }

    private WateringTopology buildWateringTopology(Catalog catalog, Integer ownerId) {
        List<AutomationRoomEntity> rooms = ownerId == null
                ? roomRepository.findAllByOrderByNameAscIdAsc()
                : roomRepository.findAllByUserIdOrderByNameAscIdAsc(ownerId);
        List<AutomationBoxEntity> boxes = ownerId == null
                ? boxRepository.findAllByOrderByNameAscIdAsc()
                : boxRepository.findAllByRoom_UserIdOrderByNameAscIdAsc(ownerId);
        Map<Integer, AutomationRoomEntity> roomsById = rooms.stream()
                .collect(Collectors.toMap(AutomationRoomEntity::getId, Function.identity()));
        Map<Integer, List<AutomationBoxPlantEntity>> plantsByBox = groupPlants(boxes);
        Map<String, List<AutomationResourceBindingEntity>> resources = groupResources(rooms, boxes);
        Map<Integer, List<AutomationData.ManualWateringBox>> boxesByPump = new LinkedHashMap<>();
        Map<Integer, List<PumpSessionData.BoxTarget>> targetsByPump = new LinkedHashMap<>();
        Map<String, List<AutomationData.ManualWateringBox>> boxesByZigbee = new LinkedHashMap<>();
        Map<String, List<PumpSessionData.BoxTarget>> targetsByZigbee = new LinkedHashMap<>();
        Map<String, AutomationResourceBindingEntity> zigbeeBindings = new LinkedHashMap<>();
        LocalDateTime now = nowUtc();

        for (AutomationBoxEntity box : boxes) {
            List<AutomationResourceBindingEntity> boxResources = resources.getOrDefault(
                    key(AutomationData.SCOPE_BOX, box.getId()),
                    List.of()
            );
            AutomationResourceBindingEntity pumpBinding = boxResources.stream()
                    .filter(binding -> AutomationData.ROLE_WATER_PUMP.equals(binding.getRole()))
                    .findFirst()
                    .orElse(null);
            if (pumpBinding == null || (pumpBinding.getNativePumpId() == null && !isZigbeeWatering(pumpBinding))) {
                continue;
            }
            AutomationRoomEntity room = roomsById.get(box.getRoomId());
            List<AutomationData.BoxPlant> plants = plantsByBox.getOrDefault(box.getId(), List.of()).stream()
                    .map(binding -> toBoxPlantData(binding, catalog.plantsById.get(binding.getPlantId())))
                    .filter(Objects::nonNull)
                    .toList();
            List<PumpSessionData.LeakTarget> leakSensors = boxResources.stream()
                    .filter(binding -> AutomationData.ROLE_LEAK_SENSOR.equals(binding.getRole()))
                    .map(binding -> toLeakTarget(binding, catalog))
                    .toList();
            AutomationData.ManualWateringBox manualBox = new AutomationData.ManualWateringBox(
                    box.getId(),
                    box.getName(),
                    box.getRoomId(),
                    room != null ? room.getName() : null,
                    box.isEnabled(),
                    plants,
                    leakSensors
            );
            PumpSessionData.BoxTarget target = new PumpSessionData.BoxTarget(
                    box.getId(),
                    box.getName(),
                    box.getRoomId(),
                    room != null ? room.getName() : null,
                    plants.stream()
                            .map(plant -> new PumpSessionData.PlantTarget(
                                    plant.id(),
                                    plant.name(),
                                    plant.rateMlPerHour(),
                                    plant.ownerId()
                            ))
                            .toList(),
                    leakSensors
            );
            if (isZigbeeWatering(pumpBinding)) {
                String key = zigbeeWateringTarget(pumpBinding).key();
                boxesByZigbee.computeIfAbsent(key, ignored -> new ArrayList<>()).add(manualBox);
                targetsByZigbee.computeIfAbsent(key, ignored -> new ArrayList<>()).add(target);
                zigbeeBindings.put(key, pumpBinding);
            } else {
                boxesByPump.computeIfAbsent(pumpBinding.getNativePumpId(), ignored -> new ArrayList<>()).add(manualBox);
                targetsByPump.computeIfAbsent(pumpBinding.getNativePumpId(), ignored -> new ArrayList<>()).add(target);
            }
        }
        return new WateringTopology(boxesByPump, targetsByPump, boxesByZigbee, targetsByZigbee, zigbeeBindings);
    }

    private AutomationData.NativePump requireOwnedPump(Integer pumpId, Catalog catalog) {
        if (pumpId == null) {
            throw new DomainException("bad_request", "Поле pump_id обязательно");
        }
        AutomationData.NativePump pump = catalog.pumpsById.get(pumpId);
        if (pump == null) {
            throw new DomainException("not_found", "Насос не найден");
        }
        return pump;
    }

    private boolean hasConfiguredLeakSensorForPump(
            Integer pumpId,
            Integer excludedBoxId,
            Catalog catalog
    ) {
        return buildWateringTopology(catalog).targetsByPump.getOrDefault(pumpId, List.of()).stream()
                .filter(target -> !Objects.equals(target.boxId(), excludedBoxId))
                .flatMap(target -> target.leakSensors().stream())
                .findAny()
                .isPresent();
    }

    private List<String> manualWateringBlockReasons(
            AutomationData.NativePump pump,
            AutomationData.NativeDevice device,
            List<AutomationData.ManualWateringBox> boxes,
            PumpSessionData.View currentSession,
            List<PumpSessionData.Probe> activeProbes
    ) {
        List<String> reasons = new ArrayList<>();
        if (!Boolean.TRUE.equals(device.isOnline()) || !Boolean.TRUE.equals(pump.isOnline())) {
            reasons.add("pump_offline");
        }
        if (currentSession != null) {
            reasons.add("pump_session_active");
        } else if (Boolean.TRUE.equals(pump.isRunning())) {
            reasons.add("pump_running");
        }
        boolean deviceBusy = activeProbes.stream()
                .anyMatch(probe -> Objects.equals(probe.deviceKey(), device.deviceId())
                        && !Objects.equals(probe.pumpId(), pump.id()));
        if (deviceBusy) {
            reasons.add("device_busy");
        }
        if (boxes.isEmpty()) {
            reasons.add("no_boxes");
        }
        if (boxes.stream().flatMap(box -> box.plants().stream()).findAny().isEmpty()) {
            reasons.add("no_plants");
        }
        if (boxes.stream()
                .flatMap(box -> box.leakSensors().stream())
                .anyMatch(sensor -> Boolean.TRUE.equals(sensor.triggered()))) {
            reasons.add("leak_triggered");
        }
        return List.copyOf(reasons);
    }

    private PumpSessionData.LeakTarget toLeakTarget(
            AutomationResourceBindingEntity binding,
            Catalog catalog
    ) {
        AutomationData.ZigbeeDevice device = findZigbeeDevice(binding, catalog);
        String property = defaultProperty(AutomationData.ROLE_LEAK_SENSOR, binding.getZigbeeProperty());
        return new PumpSessionData.LeakTarget(
                "automation-resource:" + binding.getId(),
                binding.getId(),
                binding.getSourceType(),
                zigbeeKey(
                        catalog.coordinatorPublicByInternal.get(binding.getZigbeeCoordinatorId()),
                        binding.getZigbeeIeeeAddress()
                ),
                property,
                device != null ? device.friendlyName() : null,
                isLeakAvailable(device, property),
                isLeakTriggered(device, property)
        );
    }

    private PumpSessionData.LeakState currentLeakState(
            PumpSessionData.LeakTarget target,
            Catalog catalog
    ) {
        AutomationData.ZigbeeDevice device = catalog.zigbeeByKey.get(target.externalId());
        return new PumpSessionData.LeakState(
                target.reference(),
                isLeakAvailable(device, target.property()),
                isLeakTriggered(device, target.property())
        );
    }

    private boolean isLeakAvailable(AutomationData.ZigbeeDevice device, String property) {
        if (device == null || readZigbeeFeature(device, property) == null) {
            return false;
        }
        return "online".equalsIgnoreCase(device.availability());
    }

    private boolean isLeakTriggered(AutomationData.ZigbeeDevice device, String property) {
        AutomationData.ZigbeeFeature feature = readZigbeeFeature(device, property);
        if (feature == null) {
            return false;
        }
        Object value = feature.value();
        if (Boolean.TRUE.equals(value)) {
            return true;
        }
        String normalized = value != null ? String.valueOf(value).trim() : "";
        if ("true".equalsIgnoreCase(normalized) || "ON".equalsIgnoreCase(normalized)) {
            return true;
        }
        return feature.valueOn() != null
                && normalized.equalsIgnoreCase(String.valueOf(feature.valueOn()).trim());
    }

    private Integer automationPumpId(Integer boxId) {
        AutomationResourceBindingEntity binding = resource(
                AutomationData.SCOPE_BOX,
                boxId,
                AutomationData.ROLE_WATER_PUMP
        );
        return binding != null ? binding.getNativePumpId() : null;
    }

    private void syncAutomationPump(Integer pumpId) {
        Catalog catalog = buildCatalog();
        WateringTopology topology = buildWateringTopology(catalog);
        pumpFacade.syncAutomationBindings(pumpId, topology.targetsByPump.getOrDefault(pumpId, List.of()));
    }

    private AutomationResourceBindingEntity resource(String scopeType, Integer scopeId, String role) {
        if (scopeId == null) {
            return null;
        }
        return resourceRepository.findByScopeTypeAndScopeIdAndRole(scopeType, scopeId, role).orElse(null);
    }

    private AutomationScenarioConfigEntity configFor(String scopeType, Integer scopeId, String scenarioType) {
        return configRepository.findByScopeTypeAndScopeIdAndScenarioType(scopeType, scopeId, scenarioType).orElse(null);
    }

    private AutomationScenarioStateEntity stateFor(String scopeType, Integer scopeId, String scenarioType, LocalDateTime now) {
        return stateRepository.findByScopeTypeAndScopeIdAndScenarioType(scopeType, scopeId, scenarioType)
                .orElseGet(() -> stateRepository.save(AutomationScenarioStateEntity.create(scopeType, scopeId, scenarioType, now)));
    }

    private Map<Integer, List<AutomationBoxPlantEntity>> groupPlants(List<AutomationBoxEntity> boxes) {
        List<Integer> boxIds = boxes.stream().map(AutomationBoxEntity::getId).toList();
        if (boxIds.isEmpty()) {
            return Map.of();
        }
        return boxPlantRepository.findAllByBox_IdIn(boxIds).stream()
                .collect(Collectors.groupingBy(AutomationBoxPlantEntity::getBoxId));
    }

    private Map<String, List<AutomationResourceBindingEntity>> groupResources(
            List<AutomationRoomEntity> rooms,
            List<AutomationBoxEntity> boxes
    ) {
        Map<String, List<AutomationResourceBindingEntity>> result = new HashMap<>();
        List<Integer> roomIds = rooms.stream().map(AutomationRoomEntity::getId).toList();
        if (!roomIds.isEmpty()) {
            resourceRepository.findAllByScopeTypeAndScopeIdIn(AutomationData.SCOPE_ROOM, roomIds)
                    .forEach(item -> result.computeIfAbsent(key(item.getScopeType(), item.getScopeId()), ignored -> new ArrayList<>()).add(item));
        }
        List<Integer> boxIds = boxes.stream().map(AutomationBoxEntity::getId).toList();
        if (!boxIds.isEmpty()) {
            resourceRepository.findAllByScopeTypeAndScopeIdIn(AutomationData.SCOPE_BOX, boxIds)
                    .forEach(item -> result.computeIfAbsent(key(item.getScopeType(), item.getScopeId()), ignored -> new ArrayList<>()).add(item));
        }
        return result;
    }

    private Map<String, List<AutomationScenarioConfigEntity>> groupConfigs(
            List<AutomationRoomEntity> rooms,
            List<AutomationBoxEntity> boxes
    ) {
        Map<String, List<AutomationScenarioConfigEntity>> result = new HashMap<>();
        List<Integer> roomIds = rooms.stream().map(AutomationRoomEntity::getId).toList();
        if (!roomIds.isEmpty()) {
            configRepository.findAllByScopeTypeAndScopeIdIn(AutomationData.SCOPE_ROOM, roomIds)
                    .forEach(item -> result.computeIfAbsent(key(item.getScopeType(), item.getScopeId()), ignored -> new ArrayList<>()).add(item));
        }
        List<Integer> boxIds = boxes.stream().map(AutomationBoxEntity::getId).toList();
        if (!boxIds.isEmpty()) {
            configRepository.findAllByScopeTypeAndScopeIdIn(AutomationData.SCOPE_BOX, boxIds)
                    .forEach(item -> result.computeIfAbsent(key(item.getScopeType(), item.getScopeId()), ignored -> new ArrayList<>()).add(item));
        }
        return result;
    }

    private Map<String, List<AutomationScenarioStateEntity>> groupStates(
            List<AutomationRoomEntity> rooms,
            List<AutomationBoxEntity> boxes
    ) {
        Map<String, List<AutomationScenarioStateEntity>> result = new HashMap<>();
        List<Integer> roomIds = rooms.stream().map(AutomationRoomEntity::getId).toList();
        if (!roomIds.isEmpty()) {
            stateRepository.findAllByScopeTypeAndScopeIdIn(AutomationData.SCOPE_ROOM, roomIds)
                    .forEach(item -> result.computeIfAbsent(key(item.getScopeType(), item.getScopeId()), ignored -> new ArrayList<>()).add(item));
        }
        List<Integer> boxIds = boxes.stream().map(AutomationBoxEntity::getId).toList();
        if (!boxIds.isEmpty()) {
            stateRepository.findAllByScopeTypeAndScopeIdIn(AutomationData.SCOPE_BOX, boxIds)
                    .forEach(item -> result.computeIfAbsent(key(item.getScopeType(), item.getScopeId()), ignored -> new ArrayList<>()).add(item));
        }
        return result;
    }

    private void deleteRoomResources(Integer roomId) {
        deleteBindings(AutomationData.SCOPE_ROOM, roomId);
        configRepository.deleteAllByScopeTypeAndScopeId(AutomationData.SCOPE_ROOM, roomId);
        stateRepository.deleteAllByScopeTypeAndScopeId(AutomationData.SCOPE_ROOM, roomId);
    }

    private void deleteBoxResources(Integer boxId) {
        requireWateringIdle(resource(AutomationData.SCOPE_BOX, boxId, AutomationData.ROLE_WATER_PUMP));
        boxPlantRepository.deleteAllByBox_Id(boxId);
        deleteBindings(AutomationData.SCOPE_BOX, boxId);
        configRepository.deleteAllByScopeTypeAndScopeId(AutomationData.SCOPE_BOX, boxId);
        stateRepository.deleteAllByScopeTypeAndScopeId(AutomationData.SCOPE_BOX, boxId);
    }

    private void deleteBindings(String scopeType, Integer scopeId) {
        resourceRepository.findAllByScopeTypeAndScopeId(scopeType, scopeId)
                .forEach(binding -> configRepository.deleteAllByScopeTypeAndScopeId("RESOURCE", binding.getId()));
        resourceRepository.deleteAllByScopeTypeAndScopeId(scopeType, scopeId);
    }

    private List<AutomationData.ActionLog> overviewActionLogs(
            AuthenticatedUser user,
            List<AutomationRoomEntity> rooms,
            List<AutomationBoxEntity> boxes
    ) {
        if (user.isAdmin()) {
            return actionLogRepository.findTop20ByOrderByCreatedAtDesc().stream()
                    .map(this::toActionLogData)
                    .toList();
        }
        List<AutomationActionLogEntity> logs = new ArrayList<>();
        for (AutomationRoomEntity room : rooms) {
            logs.addAll(actionLogRepository.findTop10ByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    AutomationData.SCOPE_ROOM,
                    room.getId()
            ));
        }
        for (AutomationBoxEntity box : boxes) {
            logs.addAll(actionLogRepository.findTop10ByScopeTypeAndScopeIdOrderByCreatedAtDesc(
                    AutomationData.SCOPE_BOX,
                    box.getId()
            ));
        }
        return logs.stream()
                .sorted((left, right) -> right.getCreatedAt().compareTo(left.getCreatedAt()))
                .limit(20)
                .map(this::toActionLogData)
                .toList();
    }

    private AutomationRoomEntity requireRoom(AuthenticatedUser user, Integer roomId) {
        requireAuthenticated(user);
        if (user.isAdmin()) {
            return requireRoom(roomId);
        }
        if (roomId == null) {
            throw new DomainException("bad_request", "Поле room_id обязательно");
        }
        return roomRepository.findByIdAndUserId(roomId, user.id())
                .orElseThrow(() -> new DomainException("not_found", "Помещение не найдено"));
    }

    private AutomationBoxEntity requireBox(AuthenticatedUser user, Integer boxId) {
        requireAuthenticated(user);
        if (user.isAdmin()) {
            return requireBox(boxId);
        }
        if (boxId == null) {
            throw new DomainException("bad_request", "Поле box_id обязательно");
        }
        return boxRepository.findByIdAndRoom_UserId(boxId, user.id())
                .orElseThrow(() -> new DomainException("not_found", "Бокс не найден"));
    }

    private void requireAuthenticated(AuthenticatedUser user) {
        if (user == null || user.id() == null) {
            throw new DomainException("unauthorized", "Необходимо войти в аккаунт");
        }
    }

    private AutomationRoomEntity requireRoom(Integer roomId) {
        if (roomId == null) {
            throw new DomainException("bad_request", "Поле room_id обязательно");
        }
        return roomRepository.findById(roomId)
                .orElseThrow(() -> new DomainException("not_found", "Помещение не найдено"));
    }

    private AutomationBoxEntity requireBox(Integer boxId) {
        if (boxId == null) {
            throw new DomainException("bad_request", "Поле box_id обязательно");
        }
        return boxRepository.findById(boxId)
                .orElseThrow(() -> new DomainException("not_found", "Бокс не найден"));
    }

    private Map<String, Object> defaultConfig(String scenarioType) {
        Map<String, Object> config = new LinkedHashMap<>();
        switch (scenarioType) {
            case AutomationData.SCENARIO_BOX_CLIMATE -> {
                config.put("exhaust_mode", "temperature");
                config.put("exhaust_humidity_above_percent", 60.0);
                config.put("max_c", 28.0);
                config.put("exhaust_off_below_c", 27.0);
                config.put("ac_request_above_c", 29.0);
                config.put("ac_clear_below_c", 27.0);
            }
            case AutomationData.SCENARIO_LIGHT_SCHEDULE -> {
                config.put("start_time", "06:00");
                config.put("end_time", "22:00");
                config.put("days", List.of(1, 2, 3, 4, 5, 6, 7));
            }
            case AutomationData.SCENARIO_WATERING -> {
                config.putAll(wateringPlans.defaults());
                config.put("soil_threshold_percent", 40.0);
                config.put("max_interval_hours", 48);
                config.put("stop_mode", STOP_MODE_FIXED_DURATION);
                config.put("run_seconds", 30);
                config.put("max_run_minutes", 10);
                config.put("pulse_enabled", false);
                config.put("pulse_run_minutes", 3);
                config.put("pulse_pause_minutes", 5);
                config.put("min_interval_hours", 6);
                config.put("daily_max_seconds", 1200);
            }
            default -> {
            }
        }
        return config;
    }

    private Map<String, Object> mergeDefaults(String scenarioType, Map<String, Object> config) {
        Map<String, Object> merged = defaultConfig(scenarioType);
        if (config != null) {
            merged.putAll(config);
        }
        if (AutomationData.SCENARIO_BOX_CLIMATE.equals(scenarioType)
                || AutomationData.SCENARIO_ROOM_CLIMATE.equals(scenarioType)) {
            merged.remove("min_c");
            merged.remove("off_delay_minutes");
            merged.remove("min_toggle_minutes");
        }
        return merged;
    }

    private Map<String, Object> configMap(AutomationScenarioConfigEntity config, String scenarioType) {
        return mergeDefaults(scenarioType, readJsonMap(config.getConfigJson()));
    }

    private Map<String, Object> runtimeMap(AutomationScenarioStateEntity state) {
        return readJsonMap(state != null ? state.getRuntimeJson() : null);
    }

    private boolean hasActiveWateringSession(AutomationScenarioStateEntity state) {
        Map<String, Object> runtime = runtimeMap(state);
        return asBoolean(runtime.get(RUNTIME_WATERING_ACTIVE), false);
    }

    private void clearWateringRuntime(Map<String, Object> runtime) {
        LEGACY_WATERING_RUNTIME_KEYS.forEach(runtime::remove);
    }

    private boolean isUntilDrain(Map<String, Object> cfg) {
        Object value = cfg.get("stop_mode");
        return STOP_MODE_UNTIL_DRAIN.equals(String.valueOf(value));
    }

    private int untilDrainMaxRunSeconds(Map<String, Object> cfg) {
        return minutesToSeconds(cfg.get("max_run_minutes"), 10);
    }

    private boolean pulseEnabled(Map<String, Object> cfg) {
        return asBoolean(cfg.get("pulse_enabled"), false);
    }

    private int pulseRunSeconds(Map<String, Object> cfg) {
        return minutesToSeconds(cfg.get("pulse_run_minutes"), 3);
    }

    private int pulsePauseSeconds(Map<String, Object> cfg) {
        return minutesToSeconds(cfg.get("pulse_pause_minutes"), 5);
    }

    private int minutesToSeconds(Object value, int fallbackMinutes) {
        double minutes = number(value, fallbackMinutes);
        if (minutes <= 0.0) {
            minutes = fallbackMinutes;
        }
        return Math.max(1, (int) Math.round(minutes * 60.0));
    }

    private Map<String, Object> readJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> result = objectMapper.readValue(json, MAP_TYPE);
            return result != null ? new LinkedHashMap<>(result) : new LinkedHashMap<>();
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }

    private String writeJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return String.valueOf(value);
        }
    }

    private boolean isLightScheduleActive(
            Map<String, Object> config,
            LocalDateTime nowUtc,
            String timezone
    ) {
        ZoneId zone = ZoneId.of(timezone);
        ZonedDateTime local = nowUtc.atZone(ZoneOffset.UTC).withZoneSameInstant(zone);
        int day = local.getDayOfWeek().getValue();
        Object daysValue = config.get("days");
        if (daysValue instanceof List<?> days && !days.isEmpty()) {
            boolean allowed = days.stream().anyMatch(item -> integer(item, -1) == day);
            if (!allowed) {
                return false;
            }
        }
        LocalTime start = parseTime(config.get("start_time"), LocalTime.of(6, 0));
        LocalTime end = parseTime(config.get("end_time"), LocalTime.of(22, 0));
        LocalTime current = local.toLocalTime();
        if (start.equals(end)) {
            return true;
        }
        if (start.isBefore(end)) {
            return !current.isBefore(start) && current.isBefore(end);
        }
        return !current.isBefore(start) || current.isBefore(end);
    }

    private LocalTime parseTime(Object value, LocalTime fallback) {
        if (value == null || value.toString().isBlank()) {
            return fallback;
        }
        try {
            return LocalTime.parse(value.toString());
        } catch (Exception ex) {
            return fallback;
        }
    }

    private boolean isStale(LocalDateTime ts, LocalDateTime now) {
        return ts == null || ts.isBefore(now.minusMinutes(settings.getStaleSensorMinutes()));
    }

    private ConnectionStatus connectionStatus(AutomationResourceBindingEntity binding, Catalog catalog, ResourceStatus status, LocalDateTime now) {
        if (status == null || !status.ready()) {
            return new ConnectionStatus(null, null);
        }
        if (status.connectionWarning()) {
            return new ConnectionStatus("warning", "нет связи");
        }
        LocalDateTime lastSeenAt = status.ts();
        String role = binding.getRole();
        int offlineMinutes = isSwitchRole(role) ? settings.getSwitchOfflineMinutes()
                : AutomationData.ROLE_AIR_TEMPERATURE_SENSOR.equals(role) || AutomationData.ROLE_AIR_HUMIDITY_SENSOR.equals(role)
                ? Math.max(settings.getSensorOfflineMinutes(), climateMinutes(binding, catalog))
                : isDashboardSensorRole(role) ? settings.getSensorOfflineMinutes() : settings.getResourceOfflineMinutes();
        if (lastSeenAt == null || lastSeenAt.isBefore(now.minusMinutes(offlineMinutes))) {
            return new ConnectionStatus("warning", "нет связи");
        }
        return new ConnectionStatus("ok", null);
    }

    private boolean isDashboardSensorRole(String role) {
        return AutomationData.ROLE_AIR_TEMPERATURE_SENSOR.equals(role)
                || AutomationData.ROLE_AIR_HUMIDITY_SENSOR.equals(role)
                || AutomationData.ROLE_SOIL_MOISTURE_SENSOR.equals(role);
    }

    private String defaultProperty(String role, String property) {
        String normalized = blankToNull(property);
        if (normalized != null) {
            return normalized;
        }
        if (AutomationData.ROLE_AIR_TEMPERATURE_SENSOR.equals(role)) {
            return "temperature";
        }
        if (AutomationData.ROLE_AIR_HUMIDITY_SENSOR.equals(role)) {
            return "humidity";
        }
        if (AutomationData.ROLE_SOIL_MOISTURE_SENSOR.equals(role)) {
            return "soil_moisture";
        }
        if (AutomationData.ROLE_LEAK_SENSOR.equals(role)) {
            return "water_leak";
        }
        return "state";
    }

    private String expectedNativeSensorType(String role) {
        if (AutomationData.ROLE_AIR_TEMPERATURE_SENSOR.equals(role)) {
            return "AIR_TEMPERATURE";
        }
        if (AutomationData.ROLE_AIR_HUMIDITY_SENSOR.equals(role)) {
            return "AIR_HUMIDITY";
        }
        return "SOIL_MOISTURE";
    }

    private String defaultCommandProperty(String role, String property) {
        String normalized = blankToNull(property);
        if (!isSwitchRole(role)) {
            return normalized;
        }
        return normalized != null ? normalized : "state";
    }

    private String defaultOnValue(String value) {
        String normalized = blankToNull(value);
        return normalized != null ? normalized : "ON";
    }

    private String defaultOffValue(String value) {
        String normalized = blankToNull(value);
        return normalized != null ? normalized : "OFF";
    }

    private String requiredName(String name) {
        String normalized = blankToNull(name);
        if (normalized == null) {
            throw new DomainException("bad_request", "Поле name обязательно");
        }
        return normalized;
    }

    private String normalizeRequired(String value, String field) {
        String normalized = blankToNull(value);
        if (normalized == null) {
            throw new DomainException("bad_request", "Поле " + field + " обязательно");
        }
        return normalized.toUpperCase(Locale.ROOT);
    }

    private String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isBlank() ? null : trimmed;
    }

    private double number(Object value, double fallback) {
        Double parsed = asDouble(value);
        return parsed != null ? parsed : fallback;
    }

    private int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private Double asDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value == null || value.toString().isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(value.toString());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private boolean asBoolean(Object value, boolean fallback) {
        if (value instanceof Boolean booleanValue) {
            return booleanValue;
        }
        if (value == null || value.toString().isBlank()) {
            return fallback;
        }
        String normalized = value.toString().trim();
        if ("true".equalsIgnoreCase(normalized) || "ON".equalsIgnoreCase(normalized)) {
            return true;
        }
        if ("false".equalsIgnoreCase(normalized) || "OFF".equalsIgnoreCase(normalized)) {
            return false;
        }
        return fallback;
    }

    private boolean isSwitchOn(AutomationResourceBindingEntity binding, Object currentValue) {
        if (binding == null || currentValue == null) {
            return false;
        }
        return defaultOnValue(binding.getOnValue()).equalsIgnoreCase(String.valueOf(currentValue));
    }

    private void controlAirConditioner(
            AutomationResourceBindingEntity binding,
            ResourceStatus resourceStatus,
            int requestCount,
            Catalog catalog,
            String scenarioType,
            String scopeType,
            Integer scopeId,
            String onReason,
            String offReason,
            Map<String, Object> runtime,
            LocalDateTime now
    ) {
        boolean shouldBeOn = requestCount > 0;
        String desiredState = shouldBeOn ? "ON" : "OFF";
        if (binding == null || !resourceStatus.ready() || resourceStatus.connectionWarning()) {
            updateAcControlRuntime(
                    runtime,
                    AC_PHASE_UNAVAILABLE,
                    desiredState,
                    requestCount,
                    null
            );
            return;
        }

        boolean isOn = isSwitchOn(binding, resourceStatus.value());
        boolean published = sendSwitchIfNeeded(
                binding, shouldBeOn, catalog, scenarioType, scopeType, scopeId,
                shouldBeOn ? onReason : offReason, now, null);
        if (shouldBeOn && isOn) {
            updateAcControlRuntime(runtime, AC_PHASE_COOLING, desiredState, requestCount, null);
            return;
        }
        if (!shouldBeOn && !isOn) {
            updateAcControlRuntime(runtime, AC_PHASE_IDLE, desiredState, requestCount, null);
            return;
        }

        String phase;
        if (published) {
            phase = shouldBeOn ? AC_PHASE_SWITCHING_ON : AC_PHASE_SWITCHING_OFF;
        } else {
            phase = shouldBeOn ? AC_PHASE_UNAVAILABLE : AC_PHASE_UNEXPECTED_ON;
        }
        updateAcControlRuntime(runtime, phase, desiredState, requestCount, published ? now : null);
    }

    private void updateAcControlRuntime(
            Map<String, Object> runtime,
            String phase,
            String desiredState,
            int requestCount,
            LocalDateTime commandAt
    ) {
        LocalDateTime lastCommandAt = commandAt;
        Object current = runtime.get(RUNTIME_AC_CONTROL);
        if (lastCommandAt == null && current instanceof Map<?, ?> currentMap) {
            lastCommandAt = parseDateTime(currentMap.get("last_command_at"));
        }
        Map<String, Object> acControl = new LinkedHashMap<>();
        acControl.put("phase", phase);
        acControl.put("desired_state", desiredState);
        acControl.put("request_count", requestCount);
        acControl.put("last_command_at", lastCommandAt != null ? lastCommandAt.toString() : null);
        runtime.put(RUNTIME_AC_CONTROL, acControl);
        runtime.put(RUNTIME_AC_CONTROL_STATUS, phase);
        runtime.remove(RUNTIME_AC_NEXT_TRANSITION_AT);
    }

    private LocalDateTime parseDateTime(Object value) {
        if (value == null || value.toString().isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(value.toString());
        } catch (Exception ex) {
            return null;
        }
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock);
    }

    private String key(String scopeType, Integer scopeId) {
        return scopeType + ":" + scopeId;
    }

    private record SensorValue(Double value, LocalDateTime ts) {
    }

    private record ResourceStatus(
            boolean ready,
            String reason,
            Object value,
            LocalDateTime ts,
            String label,
            boolean connectionWarning
    ) {
        static ResourceStatus notReady(String reason) {
            return new ResourceStatus(false, reason, null, null, null, false);
        }
    }

    private record ConnectionStatus(String status, String message) {
    }

    private record WateringTopology(
            Map<Integer, List<AutomationData.ManualWateringBox>> boxesByPump,
            Map<Integer, List<PumpSessionData.BoxTarget>> targetsByPump,
            Map<String, List<AutomationData.ManualWateringBox>> boxesByZigbee,
            Map<String, List<PumpSessionData.BoxTarget>> targetsByZigbee,
            Map<String, AutomationResourceBindingEntity> zigbeeBindings
    ) {
    }

    private record Catalog(
            List<AutomationData.Plant> plants,
            Map<Integer, AutomationData.Plant> plantsById,
            List<AutomationData.NativeDevice> nativeDevices,
            Map<Integer, AutomationData.NativeSensor> sensorsById,
            Map<Integer, AutomationData.NativePump> pumpsById,
            List<AutomationData.ZigbeeDevice> zigbeeDevices,
            Map<String, AutomationData.ZigbeeDevice> zigbeeByKey,
            Map<Integer, UUID> coordinatorPublicByInternal,
            Map<UUID, Integer> coordinatorInternalByPublic
    ) {
        AutomationData.ResourceCatalog toData() {
            return new AutomationData.ResourceCatalog(plants, nativeDevices, zigbeeDevices);
        }
    }
}
