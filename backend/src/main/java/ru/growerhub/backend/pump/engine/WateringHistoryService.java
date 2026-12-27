package ru.growerhub.backend.pump.engine;

import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.device.DeviceFacade;
import ru.growerhub.backend.journal.JournalFacade;
import ru.growerhub.backend.plant.PlantFacade;
import ru.growerhub.backend.pump.contract.WateringExchange.*;
import ru.growerhub.backend.pump.jpa.*;
import ru.growerhub.backend.zigbee.ZigbeeFacade;
import ru.growerhub.backend.zigbee.contract.ZigbeeWateringData;

/** Obmen faktami poliva bez komand ustrojstvam i izmenenij aktivnyh seansov. */
@Service
public class WateringHistoryService {
    private final PumpWateringSessionRepository sessions;
    private final PumpWateringSessionBoxRepository boxes;
    private final PumpWateringSessionPlantRepository plants;
    private final PumpRepository pumps;
    private final PumpPlantBindingRepository bindings;
    private final DeviceFacade devices;
    private final ZigbeeFacade zigbee;
    private final PlantFacade garden;
    private final JournalFacade journal;
    private final PumpSessionService watering;
    private final Clock clock;
    private final int limit;
    private final Duration tolerance;

    public WateringHistoryService(PumpWateringSessionRepository sessions, PumpWateringSessionBoxRepository boxes,
            PumpWateringSessionPlantRepository plants, PumpRepository pumps, PumpPlantBindingRepository bindings, @Lazy DeviceFacade devices,
            ZigbeeFacade zigbee, PlantFacade garden, JournalFacade journal, PumpSessionService watering, Clock clock,
            @Value("${deployment.local.watering-batch-size}") int limit,
            @Value("${deployment.local.reading-clock-tolerance}") Duration tolerance) {
        this.sessions=sessions; this.boxes=boxes; this.plants=plants; this.pumps=pumps; this.devices=devices;
        this.zigbee=zigbee; this.garden=garden; this.journal=journal; this.watering=watering; this.bindings=bindings;
        this.clock=clock; this.limit=limit; this.tolerance=tolerance;
    }

    private static DomainException invalid() {
        return new DomainException("bad_request","Проверьте данные истории полива");
    }

    private static <T> Map<UUID,T> reverse(Map<T,UUID> keys) {
        var result=new HashMap<UUID,T>();
        keys.forEach((id,key)->{ if (result.put(key,id)!=null) throw invalid(); });
        return result;
    }

    // Klyuch zapuska berem tolko iz proverennoj zony. Chislovye ID mezhdu bazami ne perenosim.
    private static String execution(String key, Map<?,?> replacements, boolean outgoing) {
        if (key==null || key.length()>200) return null;
        if (key.matches("rule:[0-9a-f-]{36}:[0-9]+")) return key;
        var parts=key.split(":",3);
        if (parts.length!=3 || !"watering".equals(parts[0])) return null;
        try {
            var id=replacements.get(outgoing ? Integer.valueOf(parts[1]) : UUID.fromString(parts[1]));
            return id==null ? null : "watering:"+id+":"+parts[2];
        } catch (IllegalArgumentException ex) { return null; }
    }

    private String route(PumpWateringSessionEntity s, Scope scope) {
        if (!Objects.equals(s.getUserId(),scope.ownerId())) {
            // U staryh avtomaticheskih polivov moglo ne byt avtora i klyucha ispolnitelya.
            if (s.getUserId()!=null || s.isZigbee() || s.getExecutorKey()!=null || s.getPumpId()==null
                    || s.getFinishedAt()==null || !"automation".equals(s.getSource())) return null;
            var members=plants.findAllBySession_IdOrderById(s.getId());
            if (members.isEmpty() || members.stream().anyMatch(p->!Objects.equals(p.getOwnerId(),scope.ownerId())))
                return null;
        }
        if (s.isZigbee()) {
            var path=zigbee.wateringRoute(s.getZigbeeCoordinatorId());
            return scope.routes().contains(path) && Objects.equals(s.getZigbeeCoordinatorId(),
                    zigbee.farmWateringCoordinator(scope.ownerId(),path,s.getZigbeeIeeeAddress())) ? path : null;
        }
        var path="gh/dev/"+s.getDeviceKey();
        if (s.getDeviceId()==null || !scope.routes().contains(path)) return null;
        var board=devices.getDeviceSummary(s.getDeviceId());
        return board!=null && Objects.equals(board.userId(),scope.ownerId()) && s.getDeviceKey().equals(board.deviceId()) ? path : null;
    }

    // Pryamoj pusk bez seansa teplitsy mozhet otnositsya tolko k svoemu razmeshhennomu rasteniyu i nasosu.
    private Set<Integer> directPlants(Scope scope) {
        var result=new HashSet<Integer>();
        if (scope.placedPlants().isEmpty()) return result;
        for (var board:devices.listMyDevices(scope.ownerId())) {
            if (!Objects.equals(board.userId(),scope.ownerId()) || !scope.routes().contains("gh/dev/"+board.deviceId())) continue;
            var ids=pumps.findAllByDeviceId(board.id()).stream().map(PumpEntity::getId).toList();
            if (!ids.isEmpty()) for (var b:bindings.findAllByPump_IdIn(ids))
                if (scope.placedPlants().contains(b.getPlantId())) result.add(b.getPlantId());
        }
        return result;
    }

    public Page outgoing(Scope scope, long revision, long epoch, boolean home, Receipt accepted) {
        var live=new ArrayList<Live>();
        if (home) {
            for (var s:sessions.findAllByActiveDeviceKeyIsNotNullOrderByIdAsc()) {
                if (route(s,scope)==null || s.getFinishedAt()!=null || "handover".equals(s.getPhase())) continue;
                int seconds=watering.currentActiveDurationS(s, LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC));
                for (var b:boxes.findAllBySession_IdOrderById(s.getId())) {
                    UUID zone=scope.zones().get(b.getBoxId());
                    if (zone!=null && Objects.equals(b.getRoomId(),scope.farmId()))
                        live.add(new Live(zone,s.getPhase(),s.getStartedAt(),seconds));
                }
            }
        }
        var cycles=new ArrayList<Cycle>();
        var pending=sessions.pendingHistory(scope.ownerId(),scope.farmId(),scope.generation(),PageRequest.of(0,limit));
        var direct=journal.directWaterings(scope.ownerId(),directPlants(scope),scope.generation(),limit);
        var keys=pending.isEmpty() && direct.isEmpty() ? Map.<Integer,UUID>of() : garden.farmPlantKeys(scope.ownerId());
        var attempted=LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);
        for (var s:pending) {
            // Esli zona eshche ne prishla, ne blokiruem ostalnye stranitsy istorii.
            s.historyAttemptAt=attempted;
            var path=route(s,scope);
            var zones=new ArrayList<Zone>();
            if (path!=null) {
                for (var b:boxes.findAllBySession_IdOrderById(s.getId())) {
                    UUID key=scope.zones().get(b.getBoxId());
                    if (key==null) {
                        zones.clear();
                        break;
                    }
                    var members=new ArrayList<Plant>();
                    for (var p:plants.findAllBySessionBox_IdOrderById(b.getId())) {
                        UUID member=keys.get(p.getPlantId());
                        if (member!=null && Objects.equals(p.getOwnerId(),scope.ownerId()))
                            members.add(new Plant(member,p.getPlantName(),p.getRateMlPerHour(),p.getDurationS(),p.getWaterVolumeL()));
                    }
                    zones.add(new Zone(key,b.getBoxName(),b.getRoomName(),members));
                }
            }
            if (zones.isEmpty()) continue;
            cycles.add(new Cycle(s.getId(),path,s.getChannel(),s.getZigbeeIeeeAddress(),s.getZigbeeProperty(),s.getPumpLabel(),
                    s.getSource(),s.getMode(),s.getPhase(),s.getCompletionReason(),s.getActiveDurationS(),
                    s.getPlannedDurationS(),s.getMaxActiveDurationS(),s.isPulseEnabled(),s.getPulseRunS(),s.getPulsePauseS(),
                    s.getStartedAt(),s.getFinishedAt(),s.getMeasuredWaterVolumeL(),s.getPlannedWaterVolumeL(),
                    s.getPh(),s.getFertilizersPerLiter(),s.isJournalEligible(),execution(s.getExecutionKey(),scope.zones(),true),zones));
        }
        var samples=direct.stream().filter(d->keys.containsKey(d.plant()) && d.volume()!=null)
                .map(d->new Direct(d.id(),keys.get(d.plant()),d.at(),d.seconds(),d.volume(),d.ph(),d.fertilizers())).toList();
        return new Page(scope.generation(),revision,epoch,cycles,live,accepted.sessions(),samples,accepted.direct());
    }

    private static boolean volume(Double x) { return x==null || Double.isFinite(x) && x>=0; }

    public Receipt receive(Scope scope, Page page) {
        if (page.cycles()==null || page.cycles().size()>limit || page.accepted()==null || page.accepted().size()>limit ||
                page.live()==null || page.live().size()>limit || page.direct().size()>limit ||
                page.acceptedDirect().size()>limit || !scope.generation().equals(page.generation())) throw invalid();
        if (page.live().stream().anyMatch(e->e==null || e.zone()==null || e.started()==null || e.seconds()<0 ||
                e.phase()==null || !Set.of("running","pause","stopping").contains(e.phase())) ||
                page.accepted().stream().anyMatch(Objects::isNull)) throw invalid();
        if (!page.accepted().isEmpty()) {
            for (var s:sessions.findAllById(page.accepted())) {
                if (s.getFinishedAt()==null || s.getActiveDeviceKey()!=null || s.historyAttemptAt==null ||
                        scope.generation().equals(s.historyGeneration) || route(s,scope)==null) continue;
                var links=boxes.findAllBySession_IdOrderById(s.getId());
                if (links.isEmpty() || links.stream().anyMatch(b->!Objects.equals(b.getRoomId(),scope.farmId())
                        || !scope.zones().containsKey(b.getBoxId()))) continue;
                writeJournal(s,scope.ownerId());
                s.historyGeneration=scope.generation();
            }
        }
        var zoneIds=reverse(scope.zones());
        var plantIds=page.cycles().isEmpty() && page.direct().isEmpty() ? Map.<UUID,Integer>of() : reverse(garden.farmPlantKeys(scope.ownerId()));
        var accepted=new ArrayList<Long>();
        var latest=LocalDateTime.ofInstant(clock.instant().plus(tolerance),ZoneOffset.UTC);
        for (var c:page.cycles()) {
            if (c==null || c.start()==null || c.end()==null || c.end().isBefore(c.start()) || c.end().isAfter(latest)
                    || c.seconds()<0 || c.channel()<0 || !volume(c.measured()) || !volume(c.planned())
                    || c.phase()==null || !Set.of("completed","failed").contains(c.phase())
                    || c.source()==null || !Set.of("automation","admin_manual","user_manual").contains(c.source())
                    || c.mode()==null || !Set.of("timed","until_leak").contains(c.mode())
                    || c.route()==null || !scope.routes().contains(c.route()) || c.zones()==null || c.zones().isEmpty())
                throw invalid();
            if (c.zones().stream().anyMatch(b->b==null || b.key()==null || !zoneIds.containsKey(b.key())
                    || b.plants()==null || b.plants().stream().anyMatch(p->p==null || p.key()==null ||
                    !plantIds.containsKey(p.key()) || !volume(p.litres()) || p.seconds()!=null && p.seconds()<0))) continue;
            if (merge(scope,c,zoneIds,plantIds)) accepted.add(c.id());
        }
        var rows=new ArrayList<JournalFacade.DirectWatering>();
        if (!page.direct().isEmpty() || !page.acceptedDirect().isEmpty()) {
            var allowed=directPlants(scope);
            for (var d:page.direct()) {
                if (d==null || d.plant()==null || d.at()==null || d.at().isAfter(latest) || d.seconds()<0 ||
                        d.volume()==null || !volume(d.volume()) || d.ph()!=null && !Double.isFinite(d.ph())) throw invalid();
                Integer plant=plantIds.get(d.plant());
                if (plant!=null && allowed.contains(plant))
                    rows.add(new JournalFacade.DirectWatering(d.id(),plant,d.at(),d.seconds(),d.volume(),d.ph(),d.fertilizers()));
            }
            journal.receiveDirectWaterings(scope.ownerId(),allowed,scope.generation(),rows,page.acceptedDirect());
        }
        return new Receipt(accepted,rows.stream().map(JournalFacade.DirectWatering::id).toList());
    }

    private boolean merge(Scope scope, Cycle c, Map<UUID,Integer> zoneIds, Map<UUID,Integer> plantIds) {
        var incoming=PumpWateringSessionEntity.create();
        if (c.route().startsWith("gh/dev/")) {
            if (c.ieee()!=null || c.property()!=null) throw invalid();
            var board=devices.listMyDevices(scope.ownerId()).stream()
                    .filter(d->Objects.equals(d.userId(),scope.ownerId()) && ("gh/dev/"+d.deviceId()).equals(c.route()))
                    .findFirst().orElseThrow(WateringHistoryService::invalid);
            var pump=pumps.findByDeviceIdAndChannel(board.id(),c.channel()).orElse(null);
            if (pump==null) return false;
            incoming.setDeviceKey(board.deviceId());
            incoming.setDeviceId(board.id());
            incoming.setPumpId(pump.getId());
            incoming.setExecutorKey("native:"+pump.getId());
        } else {
            if (c.ieee()==null || c.property()==null || c.property().isBlank()) throw invalid();
            var coordinator=zigbee.farmWateringCoordinator(scope.ownerId(),c.route(),c.ieee());
            if (coordinator==null) return false;
            var target=new ZigbeeWateringData.Target(coordinator,c.ieee(),c.property());
            incoming.setExecutorType("ZIGBEE_DEVICE");
            incoming.setDeviceKey(target.key());
            incoming.setExecutorKey(target.key());
            incoming.setZigbeeCoordinatorId(coordinator);
            incoming.setZigbeeIeeeAddress(c.ieee());
            incoming.setZigbeeProperty(c.property());
        }
        var s=(incoming.isZigbee()
                ? sessions.findFirstByUserIdAndExecutorKeyAndStartedAtOrderById(scope.ownerId(),incoming.getExecutorKey(),c.start())
                : sessions.findFirstByPumpIdAndStartedAtOrderById(incoming.getPumpId(),c.start())).orElse(incoming);
        if (s!=incoming && (s.getActiveDeviceKey()!=null || s.getFinishedAt()==null ||
                !c.route().equals(route(s,scope)))) return false;
        var known=new HashMap<Integer,PumpWateringSessionBoxEntity>();
        if (s!=incoming) {
            for (var b:boxes.findAllBySession_IdOrderById(s.getId())) {
                if (!Objects.equals(b.getRoomId(),scope.farmId())) throw invalid();
                known.put(b.getBoxId(),b);
            }
            // Ne perepisyvaem istoriyu na ispolnitele dannymi iz rezervnoj kopii.
            if (s.isJournalEligible() || !"executor_transfer".equals(s.getCompletionReason())) {
                writeJournal(s,scope.ownerId());
                return true;
            }
        }
        if (s==incoming) {
            s.setUserId(scope.ownerId());
            s.setChannel(c.channel());
            s.setStartedAt(c.start());
            s.setCorrelationId(UUID.randomUUID().toString().replace("-",""));
        }
        if (s.getExecutionKey()==null && "automation".equals(c.source())) {
            String key=execution(c.execution(),zoneIds,false);
            if (key!=null && sessions.findByExecutionKey(key).isEmpty()) s.setExecutionKey(key);
        }
        s.setSource(c.source()); s.setMode(c.mode()); s.setPumpLabel(c.label());
        s.setPhase(c.phase()); s.setCompletionReason(c.reason());
        s.setFinishedAt(c.end()); s.setUpdatedAt(c.end()); s.setPhaseStartedAt(c.end());
        s.setPlannedDurationS(c.duration()); s.setMaxActiveDurationS(c.maximum());
        s.setActiveDurationS(c.seconds()); s.setPulseEnabled(c.pulse());
        s.setPulseRunS(c.pulseRun()); s.setPulsePauseS(c.pulsePause());
        s.setPlannedWaterVolumeL(c.planned()); s.setMeasuredWaterVolumeL(c.measured());
        s.setPh(c.ph()); s.setFertilizersPerLiter(c.fertilizers());
        s.setJournalEligible(c.journal());
        s.historyGeneration=scope.generation();
        sessions.save(s);
        var processed=new HashSet<Integer>();
        for (var zone:c.zones()) {
            int id=zoneIds.get(zone.key());
            if (!processed.add(id)) throw invalid();
            var b=known.get(id);
            if (b==null) {
                b=PumpWateringSessionBoxEntity.create();
                b.setSession(s); b.setBoxId(id); b.setRoomId(scope.farmId());
                b.setBoxName(zone.name()); b.setRoomName(zone.farmName());
                boxes.save(b);
            }
            var saved=new HashSet<Integer>();
            for (var p:plants.findAllBySessionBox_IdOrderById(b.getId())) saved.add(p.getPlantId());
            for (var p:zone.plants()) {
                int plant=plantIds.get(p.key());
                if (!saved.add(plant)) continue;
                var entry=PumpWateringSessionPlantEntity.create();
                entry.setSession(s); entry.setSessionBox(b); entry.setOwnerId(scope.ownerId());
                entry.setPlantId(plant); entry.setPlantName(p.name()); entry.setRateMlPerHour(p.rate());
                entry.setWaterVolumeL(p.litres()); entry.setDurationS(p.seconds());
                plants.save(entry);
            }
        }
        writeJournal(s,scope.ownerId());
        return true;
    }

    private void writeJournal(PumpWateringSessionEntity s,int owner) {
        if (!s.isJournalEligible()) return;
        var targets=new ArrayList<JournalFacade.SessionWateringTarget>();
        for (var p:plants.findAllBySession_IdOrderById(s.getId())) {
            if (!Objects.equals(owner,p.getOwnerId()) || p.getDurationS()==null) continue;
            targets.add(new JournalFacade.SessionWateringTarget(s.getId(),p.getPlantId(),owner,
                    p.getDurationS(),p.getWaterVolumeL(),s.getMode(),s.getCompletionReason(),
                    p.getWaterVolumeL()==null ? "unknown" : s.getMeasuredWaterVolumeL()==null ? "estimated" : "measured"));
        }
        journal.createSessionWateringEntries(targets,s.getStartedAt(),s.getPh(),s.getFertilizersPerLiter());
    }
}
