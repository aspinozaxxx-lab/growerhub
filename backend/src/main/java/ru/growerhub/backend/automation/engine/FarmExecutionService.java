package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.automation.jpa.*;
import ru.growerhub.backend.common.config.LocalFarmSettings;
import ru.growerhub.backend.common.contract.*;
import ru.growerhub.backend.pump.contract.WateringExchange;

@Service
public class FarmExecutionService {
    @org.springframework.beans.factory.annotation.Value("${deployment.local.handoff-checkpoint-limit}")
    private org.springframework.util.unit.DataSize handoffCheckpointLimit;
    private final FarmExecutionRepository farms;
    private final FarmExecutionTargetRepository targets;
    private final FarmExecutionChangeRepository changes;
    private final AutomationRoomRepository rooms;
    private final AutomationBoxRepository boxes;
    private final LocalFarmSettings local;
    private final Clock clock;
    private final java.nio.file.Path maintenanceBarrier;
    @org.springframework.beans.factory.annotation.Value("${deployment.local.login-link-freshness}")
    private java.time.Duration loginLinkFreshness;
    public boolean recentContact(FarmExecutionEntity farm) {
        return farm.lastContact != null && !farm.lastContact.isBefore(clock.instant().minus(loginLinkFreshness));
    }
    @org.springframework.beans.factory.annotation.Value("${deployment.local.standby-lease}")
    private java.time.Duration standbyLease;
    @org.springframework.beans.factory.annotation.Value("${deployment.local.exchange-period}")
    private java.time.Duration exchangePeriod;
    private record LiveReport(UUID generation,long revision,long epoch,Instant until,List<WateringExchange.Live> entries) {}
    private final Map<Integer,LiveReport> liveWatering=new java.util.concurrent.ConcurrentHashMap<>();

    public WateringExchange.Scope wateringScope(FarmExecutionEntity f,long revision) {
        var zoneKeys=exchangeZones(f,revision);
        return new WateringExchange.Scope(f.farmId,rooms.findById(f.farmId).orElseThrow().getUserId(),
                f.generation,registeredRoutes(f.farmId),zoneKeys);
    }

    public Map<Integer,UUID> exchangeZones(FarmExecutionEntity f,long revision) {
        if (f.revision!=revision || leased(f) || f.handoffId!=null ||
                f.standbyPhase!=null && !"local".equals(f.standbyPhase))
            throw conflict("Исполнитель фермы изменился");
        var zoneKeys=new HashMap<Integer,UUID>();
        for (var b:boxes.findAllByRoom_IdOrderByNameAscIdAsc(f.farmId)) zoneKeys.put(b.getId(),b.getFarmLinkId());
        return zoneKeys;
    }

    public void rememberWatering(FarmExecutionEntity f, WateringExchange.Page page) {
        if (page.live().isEmpty()) liveWatering.remove(f.farmId);
        else liveWatering.put(f.farmId,new LiveReport(f.generation,f.revision,f.standbyEpoch,
                clock.instant().plus(exchangePeriod.multipliedBy(2)),List.copyOf(page.live())));
    }

    public WateringExchange.Live liveWatering(AutomationBoxEntity box) {
        if (box.getRoomId()==null || local.enabled()) return null;
        var report=liveWatering.get(box.getRoomId());
        if (report==null) return null;
        var f=farms.findById(box.getRoomId()).orElse(null);
        if (f==null || !clock.instant().isBefore(report.until()) || !report.generation().equals(f.generation)
                || report.revision()!=f.revision || report.epoch()!=f.standbyEpoch || !"local".equals(f.authority)
                || !"reliability".equals(f.mode) || f.handoffId!=null
                || f.standbyPhase!=null && !"local".equals(f.standbyPhase)) {
            liveWatering.remove(box.getRoomId(),report);
            return null;
        }
        return report.entries().stream().filter(e->box.getFarmLinkId().equals(e.zone())).findFirst().orElse(null);
    }
    public void localHeartbeat() {
        if (local.enabled() && !local.observeOnly() && !paused()) farms.heartbeat(clock.instant());
    }
    private final SecureRandom random = new SecureRandom();

    public FarmExecutionService(FarmExecutionRepository farms, FarmExecutionTargetRepository targets,
            FarmExecutionChangeRepository changes, AutomationRoomRepository rooms, AutomationBoxRepository boxes,
            LocalFarmSettings local, Clock clock,@org.springframework.beans.factory.annotation.Value("${deployment.local.update-barrier}") java.nio.file.Path maintenanceBarrier) {
        this.farms = farms; this.targets = targets; this.changes = changes;
        this.rooms = rooms; this.boxes = boxes; this.local = local; this.clock = clock;
        this.maintenanceBarrier=maintenanceBarrier;
    }
    private DomainException conflict(String message) { return new DomainException("conflict", message); }

    private void own(int id, AuthenticatedUser user, boolean lock) {
        if (user == null || (lock ? rooms.lockOwned(id, user.id()) : rooms.findByIdAndUserId(id, user.id())).isEmpty())
            throw new DomainException("not_found", "Ферма не найдена");
    }
    private FarmExecutionEntity record(int id) {
        return farms.lock(id).orElseGet(() -> {
            var f = new FarmExecutionEntity();
            f.farmId = id; f.generation = UUID.randomUUID(); f.authority = local.enabled() ? "unassigned" : "cloud";
            f.mode = local.enabled() ? "observation" : "cloud";
            return farms.saveAndFlush(f);
        });
    }
    private List<FarmExecutionChangeEntity> pendingRows(FarmExecutionEntity f) {
        return changes.findByFarmIdAndGenerationAndStatusOrderByRequestedAtDesc(f.farmId, f.generation, "pending");
    }
    private List<Change> pending(FarmExecutionEntity f) {
        return pendingRows(f).stream().map(c -> new Change(c.id, c.mode, c.requestedAt, c.applyAfter,c.keepLink)).toList();
    }
    private List<Change> outstanding(FarmExecutionEntity f) {
        var inProgress=applying(f);
        return inProgress.isEmpty() ? pending(f) : inProgress;
    }
    private List<Change> applying(FarmExecutionEntity f) {
        return changes.findByFarmIdAndGenerationAndStatusOrderByRequestedAtDesc(f.farmId,f.generation,"applying")
                .stream().map(c->new Change(c.id,c.mode,c.requestedAt,c.applyAfter,c.keepLink)).toList();
    }
    private String connection(FarmExecutionEntity f) {
        if (f.linkHash == null) return "unlinked";
        if ("autonomous".equals(f.mode)) return "paused";
        if (f.lastContact == null) return "waiting";
        return recentContact(f) ? "online" : "offline";
    }
    public boolean hasHomeExecutor(Integer owner) { return !local.enabled() && farms.hasDelegatedFarm(owner); }
    public FarmExecutionEntity homeRoute(String topic) {
        if (local.enabled()) return null;
        return targets.findById(topic).flatMap(t -> farms.findById(t.farmId))
                .filter(f -> !"cloud".equals(f.authority) && !leased(f)).orElse(null);
    }
    public boolean leased(FarmExecutionEntity f) {
        return !local.enabled() && "local".equals(f.authority) && "reliability".equals(f.mode)
                && "cloud".equals(f.standbyPhase) && f.standbyUntil != null && clock.instant().isBefore(f.standbyUntil);
    }
    private StandbyStatus standbyStatus(FarmExecutionEntity f) {
        if (f.handoffId!=null) return new StandbyStatus("waiting",null);
        if (!"reliability".equals(f.mode) || !"local".equals(f.authority)) return null;
        if (local.enabled()) {
            var gate=localGate(f);
            if (gate==null) return null;
            return new StandbyStatus("local".equals(gate) && "island".equals(f.standbyPhase) ? "local_waiting_history" : gate, null);
        }
        if (f.standbyPhase==null) return null;
        String executor=leased(f) ? "cloud" : "local".equals(f.standbyPhase) ? "local" : "waiting";
        return new StandbyStatus(executor, f.standbyContact);
    }
    private String localGate(FarmExecutionEntity f) {
        if (!local.enabled() || f.nodeToken==null) return null;
        var path=maintenanceBarrier.resolveSibling("standby-"+f.farmId+".json");
        try {
            var data=java.nio.file.Files.readString(path);
            if (data.length()>1024) return "waiting";
            var gate=gateReader.readTree(data);
            if (!f.generation.toString().equals(gate.path("generation").asText())) return "waiting";
            return switch (gate.path("owner").asText()) {
                case "local" -> "local";
                case "cloud" -> "cloud";
                default -> "waiting";
            };
        } catch (java.nio.file.NoSuchFileException e) {
            return f.standbyPhase==null ? null : "waiting";
        } catch (java.io.IOException | RuntimeException e) { return "waiting"; }
    }
    private static final com.fasterxml.jackson.databind.ObjectMapper gateReader=new com.fasterxml.jackson.databind.ObjectMapper();

    public StandbyReceipt standby(int id,String token,StandbyRequest request) {
        if (request==null || request.generation()==null || request.epoch()<1 || request.epoch()==Long.MAX_VALUE)
            throw conflict("Проверьте подтверждение службы координатора");
        var f=settingsCloud(id,token,request.generation());
        if (f.handoffId!=null && !"probe".equals(request.action())) throw conflict("Выполняется смена исполнителя фермы");
        if (f.revision!=request.revision() || (!"probe".equals(request.action()) && request.epoch()<f.standbyEpoch))
            throw conflict("Поколение или режим фермы изменились");
        Instant now=clock.instant();
        com.fasterxml.jackson.databind.node.ObjectNode outgoing=null;
        switch (Objects.toString(request.action(),"")) {
            case "probe" -> { return new StandbyReceipt(f.standbyEpoch,f.standbyPhase,0,null); }
            case "resume" -> {
                if (!"cloud".equals(f.standbyPhase) || leased(f) || request.epoch()!=f.standbyEpoch+1)
                    throw conflict("Подтвердите новый срок резервного управления");
                f.standbyEpoch=request.epoch(); f.standbySince=now; f.standbyUntil=now.plus(standbyLease);
            }
            case "assume" -> {
                if (request.epoch()>f.standbyEpoch) {
                    if (leased(f)) throw conflict("Предыдущее право управления ещё действует");
                    if (request.runtime()!=null) request.runtime().remove("localMergeSince");
                    if (request.runtime()!=null && !farms.acceptRuntime(id, request.runtime().toString()))
                        throw conflict("Журнал выполнения ещё не принят");
                    f.standbyWaterReady=request.runtime()!=null;
                    f.standbyEpoch=request.epoch(); f.standbySince=now; f.standbyPhase="cloud";
                } else if (!"cloud".equals(f.standbyPhase) || !leased(f)) {
                    throw conflict("Для повторной передачи нужен новый номер");
                }
                f.standbyUntil=now.plus(standbyLease);
            }
            case "renew" -> {
                if (request.epoch()!=f.standbyEpoch || !leased(f)) throw conflict("Право управления истекло");
                f.standbyUntil=now.plus(standbyLease);
            }
            case "close", "home" -> {
                if (request.epoch()==f.standbyEpoch && "local".equals(f.standbyPhase) && !"home".equals(request.action()))
                    throw conflict("Домашний сервер уже принял управление");
                if ("home".equals(request.action()) && leased(f))
                    throw conflict("Сначала отзовите облачное управление");
                f.standbyEpoch=request.epoch(); f.standbyUntil=null;
                f.standbyPhase="home".equals(request.action()) ? "local" : "closed";
                if ("close".equals(request.action())) {
                    try { outgoing=(com.fasterxml.jackson.databind.node.ObjectNode) gateReader.readTree(farms.standbyRuntime(id)); }
                    catch (java.io.IOException e) { throw conflict("Не удалось прочитать журнал резервного исполнителя"); }
                }
            }
            default -> throw conflict("Неизвестный этап передачи управления");
        }
        f.standbyContact=now;
        return new StandbyReceipt(f.standbyEpoch,f.standbyPhase,leased(f) ? Math.toIntExact(standbyLease.toSeconds()) : 0,outgoing);
    }
    private Status view(FarmExecutionEntity f) {
        return new Status(f.farmId,local.enabled(),local.observeOnly(),f.authority,f.mode,f.revision,f.lastContact,pending(f),applying(f),f.linkHash!=null,local.enabled() ? localOnlyBoards(f.farmId) : List.of(),
                connection(f), f.linkHash == null || f.homeOrigin == null ? null : f.homeOrigin+"/app/",standbyStatus(f),f.homeSwitchCapable && (!"cloud".equals(f.authority) || "parked".equals(f.standbyPhase)));
    }
    public Status status(int id, AuthenticatedUser user) {
        own(id, user, false);
        return farms.findById(id).map(this::view).orElseGet(() -> new Status(id,local.enabled(),local.observeOnly(),
                local.enabled() ? "unassigned" : "cloud", local.enabled() ? "observation" : "cloud",0,null,List.of(),List.of(),false,List.of(),"unlinked",null,null,false));
    }
    public Status plan(int id, AuthenticatedUser user, Plan request) {
        own(id, user, true);
        var f = record(id);
        if (request == null || request.id() == null || !Set.of("cloud","autonomous","reliability").contains(Objects.toString(request.mode(),"")))
            throw conflict("Выберите режим работы фермы");
        var previous = changes.findById(request.id());
        if (previous.isPresent()) {
            var c = previous.get();
            if (c.farmId != id || !c.generation.equals(f.generation) || !c.mode.equals(request.mode()) || c.baseRevision != request.expectedRevision() || !Objects.equals(c.keepLink,request.keepLink()))
                throw conflict("Этот запрос уже отправлен с другими параметрами");
            return view(f);
        }
        if (f.revision != request.expectedRevision()) throw conflict("Настройки уже изменились. Обновите страницу");
        if (local.observeOnly()) throw conflict("Эта установка пока работает в режиме наблюдения");
        boolean emergency=!local.enabled() && "cloud".equals(request.mode()) && request.keepLink()==null;
        if (f.handoffId!=null && !emergency) throw conflict("Дождитесь завершения смены исполнителя");
        if (local.enabled() && !canExecute(f)) throw conflict("Сначала передайте управление локальному серверу");
        boolean managed=request.keepLink()!=null;
        if (managed && (local.enabled() || f.linkHash==null || !Set.of("cloud","reliability").contains(request.mode())))
            throw conflict("Смена исполнителя доступна на сайте для связанной фермы");
        boolean unlink=managed && !request.keepLink() && "cloud".equals(request.mode()) && "cloud".equals(f.authority);
        if (managed && !unlink && (!f.homeSwitchCapable ||
                ("cloud".equals(request.mode()) && (!"reliability".equals(f.mode) || !"local".equals(f.authority))) ||
                ("reliability".equals(request.mode()) && (!request.keepLink() || !"cloud".equals(f.authority)))))
            throw conflict("Для штатной передачи нужен обновлённый домашний GrowerHub с доступом к облаку");
        if (!managed && !local.enabled() && "cloud".equals(f.authority) && f.handoffId==null)
            throw conflict("Ферма уже работает в облаке");
        if (local.enabled() && "cloud".equals(request.mode())) throw conflict("Возврат всей фермы в облако подтверждается на сайте");
        if (local.enabled() && f.nodeToken==null && "reliability".equals(request.mode())) throw conflict("Для обмена нужен привязанный облачный аккаунт");
        if (!(emergency && f.handoffId!=null) && !changes.findByFarmIdAndGenerationAndStatusOrderByRequestedAtDesc(id,f.generation,"applying").isEmpty())
            throw conflict("Дождитесь подтверждения уже принятой смены режима");
        if (!local.enabled() && f.linkHash == null && !"cloud".equals(request.mode())) throw conflict("Сначала привяжите домашний сервер");
        Instant now = clock.instant();
        for (var old : pendingRows(f)) old.status = "superseded";
        var c = new FarmExecutionChangeEntity();
        c.id = request.id(); c.farmId = id; c.generation = f.generation; c.mode = request.mode(); c.baseRevision = f.revision; c.keepLink=request.keepLink();
        c.status = "pending"; c.requestedAt = now;
        c.applyAfter = request.applyAfter() == null || request.applyAfter().isBefore(now) ? now : request.applyAfter();
        if (unlink) {
            if (c.applyAfter.isAfter(now)) throw conflict("Отвязку можно выполнить сразу");
            c.status="applied"; f.revision++; f.acceptedChange=c.id;
            unlink(f);
        }
        changes.saveAndFlush(c);
        return view(f);
    }
    public Status cancel(int id, AuthenticatedUser user, UUID change) {
        own(id, user, true);
        var f = record(id);
        var c = changes.findById(change).filter(x -> x.farmId == id && x.generation.equals(f.generation))
                .orElseThrow(() -> new DomainException("not_found","Запланированное изменение не найдено"));
        if ("applied".equals(c.status) || "applying".equals(c.status)) throw conflict("Изменение уже принято в исполнение");
        c.status = "cancelled";
        return view(f);
    }
    private static String digest(String raw) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public Pairing pair(int id, AuthenticatedUser user, Set<String> ownedRoutes) {
        own(id, user, true);
        var f = record(id);
        if (local.enabled() || !"cloud".equals(f.authority) || f.handoffId!=null) throw conflict("Привязка доступна на сайте для фермы с облачным управлением");
        if (f.linkHash!=null && "parked".equals(f.standbyPhase)) throw conflict("Домашний сервер уже привязан");
        for (var row : pendingRows(f)) row.status = "superseded";
        byte[] bytes = new byte[32]; random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        targets.deleteAll(targets.findByFarmId(id).stream().filter(r->!ownedRoutes.contains(r.topicBase)).toList());
        for (String topic : ownedRoutes) {
            var route = targets.findById(topic).orElseGet(FarmExecutionTargetEntity::new);
            if (route.farmId != null && route.farmId != id) throw conflict("Координатор или Grovika уже переданы другой ферме");
            route.topicBase = topic; route.farmId = id; targets.save(route);
        }
        f.homeSwitchCapable=false; f.standbyPhase=null; f.standbyEpoch=0; f.standbyUntil=null; f.standbyContact=null; f.standbySince=null;
        f.generation = UUID.randomUUID(); f.linkHash = digest(token); f.lastContact = null; f.homeOrigin = null;
        f.checkpoint=null; f.settingsBase=null; f.settingsConflicts=null;
        f.pairingCodeHash=null; f.pairingCodeUntil=null;
        return new Pairing(id, f.generation, token);
    }
    public Code pairingCode(Pairing p) {
        var f=farms.lock(p.farmId()).orElseThrow();
        byte[] data=new byte[8]; random.nextBytes(data);
        var code=HexFormat.of().withUpperCase().formatHex(data);
        f.pairingCodeHash=digest(code); f.pairingCodeUntil=clock.instant().plusSeconds(600);
        return new Code(p.farmId()+"-"+String.join("-",code.substring(0,4),code.substring(4,8),code.substring(8,12),code.substring(12)),f.pairingCodeUntil);
    }
    public Pairing redeem(String code) {
        if (local.enabled() || code==null || !code.matches("[1-9][0-9]{0,8}(?:-[A-F0-9]{4}){4}"))
            throw conflict("Проверьте одноразовый код с сайта");
        var parts=code.split("-",2); int farm=Integer.parseInt(parts[0]);
        var f=farms.lock(farm).orElseThrow(()->conflict("Код ещё не выпущен или истёк"));
        var hash=digest(parts[1].replace("-",""));
        if (!"cloud".equals(f.authority) || f.pairingCodeHash==null || f.pairingCodeUntil==null || !clock.instant().isBefore(f.pairingCodeUntil) ||
                !MessageDigest.isEqual(hash.getBytes(StandardCharsets.US_ASCII),f.pairingCodeHash.getBytes(StandardCharsets.US_ASCII)))
            throw conflict("Код уже использован или истёк. Получите новый код на сайте");
        byte[] key=new byte[32]; random.nextBytes(key);
        String token=Base64.getUrlEncoder().withoutPadding().encodeToString(key);
        f.linkHash=digest(token); f.pairingCodeHash=null; f.pairingCodeUntil=null;
        return new Pairing(farm,f.generation,token);
    }
    private FarmExecutionEntity linked(int id,String token,UUID generation) {
        if (token == null || token.length() != 43) throw new DomainException("forbidden","Недействительная привязка");
        var f = farms.lock(id).orElseThrow(() -> new DomainException("forbidden","Недействительная привязка"));
        if (f.linkHash == null || !f.generation.equals(generation) || !MessageDigest.isEqual(
                f.linkHash.getBytes(StandardCharsets.US_ASCII),digest(token).getBytes(StandardCharsets.US_ASCII)))
            throw new DomainException("forbidden","Недействительная привязка");
        return f;
    }
    public Status importPairing(int id, AuthenticatedUser user, Pairing p) {
        own(id,user,true);
        if (!local.enabled() || p == null || p.farmId() != id || p.generation() == null || p.token() == null || !p.token().matches("[A-Za-z0-9_-]{43}"))
            throw conflict("Проверьте файл привязки и номер фермы");
        var f = record(id);
        if (!"unassigned".equals(f.authority) && !f.generation.equals(p.generation()))
            throw conflict("Сначала завершите возврат этой фермы в облако");
        if (!f.generation.equals(p.generation())) { f.checkpoint=null; f.settingsBase=null; f.settingsConflicts=null; f.homeOrigin=null; f.lastContact=null; }
        f.generation = p.generation(); f.linkHash = digest(p.token()); f.nodeToken = p.token();
        return view(f);
    }
    public Receipt exchange(int id, String token, Report r) {
        if (local.enabled() || r == null) throw new DomainException("forbidden","Недействительная привязка");
        var f = linked(id,token,r.generation());
        if ("local".equals(f.authority) && f.handoffId==null && r.revision() > f.revision) {
            if (!Set.of("autonomous","reliability").contains(Objects.toString(r.mode(),""))) throw conflict("Некорректный режим узла");
            f.mode = r.mode(); f.revision = r.revision(); f.acceptedChange = r.appliedChange();
            if (f.acceptedChange != null) changes.findById(f.acceptedChange)
                .filter(c -> c.farmId == id && c.generation.equals(f.generation) && "applying".equals(c.status))
                .ifPresent(c -> c.status = "applied");
            for (var row : changes.findByFarmIdAndGenerationAndStatusOrderByRequestedAtDesc(id,f.generation,"applying"))
                if (row.baseRevision<f.revision) row.status="superseded";
            for (var row : pendingRows(f))
                if (row.baseRevision<f.revision && row.mode.equals(r.mode())) row.status="superseded";
                else if (row.baseRevision<f.revision && !"cloud".equals(row.mode)) row.baseRevision=f.revision;
        }
        if (Boolean.TRUE.equals(r.switchCapable())) f.homeSwitchCapable=true;
        f.homeOrigin = ru.growerhub.backend.common.util.HomeWebOrigin.optional(r.homeOrigin());
        f.lastContact = clock.instant();
        return new Receipt(f.generation, f.authority, f.mode, f.revision,f.lastContact,outstanding(f));
    }
    public Status freeze(int id, AuthenticatedUser user,Set<String> routes) {
        own(id,user,true);
        var f = record(id);
        if (local.enabled() || f.linkHash == null || !"cloud".equals(f.authority) || f.handoffId!=null || "parked".equals(f.standbyPhase) || f.lastContact == null ||
                f.lastContact.isBefore(clock.instant().minusSeconds(60)) || routes.isEmpty() ||
                !routes.equals(targets.findByFarmId(id).stream().map(t->t.topicBase).collect(java.util.stream.Collectors.toSet())))
            throw conflict("Перед передачей управления нужен подключённый локальный сервер");
        f.authority = "fenced"; f.mode = "handover"; f.revision++;
        return view(f);
    }
    public Receipt grant(int id, String token, Transition request) {
        if (local.enabled() || request == null || request.checkpoint() == null || !request.checkpoint().matches("[0-9a-f]{64}"))
            throw conflict("Не подтверждена контрольная сумма снимка остановленной фермы");
        var f = linked(id,token,request.generation());
        if (!Objects.equals(f.checkpoint,request.checkpoint())) throw conflict("Снимок не совпадает с подтверждением передачи");
        if ("fenced".equals(f.authority) && f.revision == request.revision()) {
            f.authority="local"; f.mode="reliability"; f.revision++; f.lastContact=clock.instant();
        } else if (!"local".equals(f.authority)) throw conflict("Передача управления уже изменилась");
        return new Receipt(f.generation,f.authority,f.mode,f.revision,f.lastContact,pending(f));
    }
    public Status abortHandover(int id,AuthenticatedUser owner) {
        own(id,owner,true);
        var farm=record(id);
        if (local.enabled() || !"fenced".equals(farm.authority)) throw conflict("Передача уже изменилась");
        farm.generation=UUID.randomUUID(); farm.checkpoint=null; farm.linkHash=null; farm.lastContact=null; farm.homeOrigin=null;
        farm.pairingCodeHash=null; farm.pairingCodeUntil=null; farm.authority="cloud"; farm.mode="cloud"; farm.revision++;
        return view(farm);
    }
    public Status seal(int id, AuthenticatedUser user, Transition request) {
        own(id,user,true);
        var f=record(id);
        if (request==null || !f.generation.equals(request.generation()) || request.revision()!=f.revision || request.checkpoint()==null ||
                !request.checkpoint().matches("[0-9a-f]{64}") || !"fenced".equals(f.authority))
            throw conflict("Снимок можно подтвердить только после остановки облачного исполнителя");
        f.checkpoint=request.checkpoint();
        return view(f);
    }
    public List<NodeWork> localNodes() {
        if (!local.enabled() || paused()) return List.of();
        return farms.findAll().stream().filter(f -> f.nodeToken!=null || "local".equals(f.authority)).map(f -> new NodeWork(f.farmId, f.generation,
                f.nodeToken,f.authority,f.mode,f.revision,f.acceptedChange,f.reportDue,f.checkpoint)).toList();
    }
    public FarmExecutionEntity settingsLocal(int id,UUID generation) {
        var f=farms.lock(id).orElseThrow();
        if (!local.enabled() || local.observeOnly() || !f.generation.equals(generation) || !"local".equals(f.authority)
                || !"reliability".equals(f.mode) || f.nodeToken==null) throw conflict("Обмен сейчас выключен");
        return f;
    }
    public FarmExecutionEntity settingsCloud(int id,String token,UUID generation) {
        var f=linked(id,token,generation);
        if (local.enabled() || !"local".equals(f.authority) || !"reliability".equals(f.mode)) throw conflict("Обмен сейчас выключен");
        return f;
    }
    public FarmExecutionEntity ownedRecord(int id,AuthenticatedUser owner) { own(id,owner,true); return record(id); }
    public void releaseAccess(int id,String token,UUID generation) {
        if (local.enabled()) throw conflict("Каталог выпусков доступен на сайте");
        linked(id,token,generation);
    }
    public FarmExecutionEntity transferAccess(int id,String token,UUID generation) {
        if (local.enabled()) throw conflict("Передача инициируется на домашнем сервере");
        return linked(id,token,generation);
    }
    public boolean observeOnly() { return local.observeOnly(); }
    public Set<String> registeredRoutes(int farmId) {
        var routes = new TreeSet<String>();
        for (var target : targets.findByFarmId(farmId)) if (!target.localOnly) routes.add(target.topicBase);
        return routes;
    }

    public FarmExecutionTargetEntity sharedTarget(int id, String topic) {
        return targets.findById(topic).filter(t -> !t.localOnly && t.farmId == id)
                .orElseThrow(() -> new DomainException("not_found","Координатор не найден"));
    }
    public boolean targetBelongs(int id,String topic) { return targets.findById(topic).map(t -> Objects.equals(t.farmId,id)).orElse(false); }
    public boolean updatesOnline() {
        return local.enabled() && farms.findAll().stream().noneMatch(f->"autonomous".equals(f.mode) ||
                outstanding(f).stream().anyMatch(c->"autonomous".equals(c.mode()) && !c.applyAfter().isAfter(clock.instant())));
    }
    private boolean paused() { return local.enabled() && java.nio.file.Files.exists(maintenanceBarrier); }
    public void received(NodeWork sent, Receipt receipt) {
        if (!local.enabled() || receipt==null || !sent.generation().equals(receipt.generation())) return;
        var f=farms.lock(sent.farmId()).orElseThrow();
        if (!f.generation.equals(receipt.generation()) || f.revision != sent.revision()) return;
        f.lastContact=clock.instant(); f.reportDue=false;
        if (f.handoffId!=null) {
            if (receipt.revision()==f.revision+1 && f.handoffRoute!=null && f.handoffRoute.equals(receipt.authority())) {
                finishLocalHandoff(f,receipt);
            } else if (receipt.revision()==f.revision && f.handoffRoute==null &&
                    receipt.pending().stream().noneMatch(c -> c.id().equals(f.handoffId))) {
                clearHandoff(f);
            }
            return;
        }
        if (!local.observeOnly() && "unassigned".equals(f.authority) && f.checkpoint!=null &&
                f.checkpoint.equals(sent.checkpoint()) && "local".equals(receipt.authority()) && receipt.revision()==f.revision+1) {
            f.authority="local"; f.mode=receipt.mode(); f.revision=receipt.revision();
        }
    }
    public Status standalone(int id,AuthenticatedUser user,Set<String> routes) {
        own(id,user,true);
        var f=record(id);
        if (!local.enabled() || local.observeOnly() || f.linkHash!=null || !"unassigned".equals(f.authority))
            throw conflict("Автономный запуск доступен только для новой локальной фермы");
        if (f.checkpoint!=null) throw conflict("Для этой фермы требуется передача управления");
        setTargets(f,routes);
        f.authority="local"; f.mode="autonomous"; f.revision=1;
        return view(f);
    }
    public void initializeNewFarm(int id,AuthenticatedUser owner) {
        if (local.enabled() && !local.observeOnly()) standalone(id,owner,Set.of());
    }
    public void updateLocalRoutes(int id, Set<String> routes, java.util.function.Predicate<String> confirmedOfflineBoard) {
        if (!local.enabled() || local.observeOnly()) return;
        var farm = farms.lock(id).orElse(null);
        if (farm == null || !"local".equals(farm.authority)) return;
        if (farm.nodeToken != null) {
            for (String route : routes) {
                if (targets.findById(route).isPresent()) continue;
                if (!"autonomous".equals(farm.mode) || !route.matches("gh/dev/GROVIKA_[A-F0-9]{6}") ||
                        !confirmedOfflineBoard.test(route.substring("gh/dev/".length())))
                    throw conflict("Для новой Grovika включите автономный режим и дождитесь показания платы с локального MQTT");
                var target = new FarmExecutionTargetEntity();
                target.farmId = id;
                target.topicBase = route;
                target.localOnly = true;
                targets.save(target);
            }
        }
        setTargets(farm, routes);
    }
    public List<String> localOnlyBoards(int farm) {
        return targets.findByFarmId(farm).stream().filter(t -> t.localOnly && t.topicBase.startsWith("gh/dev/"))
                .map(t -> t.topicBase.substring("gh/dev/".length())).sorted().toList();
    }
    public void verifyCommissioningOrigin(int id, String token, UUID generation) {
        if (local.enabled() || token == null || token.length() != 43 || generation == null ||
                !farms.existsByFarmIdAndGenerationAndLinkHash(id, generation, digest(token)))
            throw new DomainException("forbidden", "Недействительная привязка");
    }
    public List<String> registerCloudBoards(int farm, Set<String> boards) {
        var accepted = new ArrayList<String>();
        for (String board : boards) {
            String topic = "gh/dev/" + board;
            var target = targets.findById(topic).orElseGet(FarmExecutionTargetEntity::new);
            if (target.farmId != null && target.farmId != farm) continue;
            target.farmId = farm;
            target.topicBase = topic;
            targets.save(target);
            accepted.add(board);
        }
        return List.copyOf(accepted);
    }
    public void confirmRegisteredBoard(NodeWork node, String device) {
        var farm = farms.lock(node.farmId()).orElseThrow();
        if (!local.enabled() || !farm.generation.equals(node.generation()) || farm.revision != node.revision() ||
                !"local".equals(farm.authority) || !"reliability".equals(farm.mode)) return;
        targets.findById("gh/dev/" + device).filter(t -> t.farmId.equals(farm.farmId)).ifPresent(t -> t.localOnly = false);
    }
    private void setTargets(FarmExecutionEntity f,Set<String> routes) {
        for (String topic : routes) {
            var existing=targets.findById(topic).orElseGet(FarmExecutionTargetEntity::new);
            if (existing.farmId!=null && !existing.farmId.equals(f.farmId)) throw conflict("Этот канал уже принадлежит другой ферме");
            existing.topicBase=topic; existing.farmId=f.farmId; targets.save(existing);
        }
    }
    public Receipt claimRemote(int id,String token,Transition request) {
        if (local.enabled() || request==null) throw conflict("Недоступно для этого узла");
        var f=linked(id,token,request.generation());
        var c=changes.findById(request.change()).filter(a -> a.farmId==id && a.generation.equals(f.generation)).orElseThrow(() -> conflict("Запрос отменён"));
        if (!"local".equals(f.authority) || f.handoffId!=null || c.keepLink!=null || f.revision!=request.revision() || c.baseRevision!=f.revision ||
                c.applyAfter.isAfter(clock.instant()) || !Set.of("pending","applying").contains(c.status)) throw conflict("Запрос уже изменён");
        c.status="applying";
        return new Receipt(f.generation,f.authority,f.mode,f.revision,f.lastContact,List.of(new Change(c.id,c.mode,c.requestedAt,c.applyAfter,c.keepLink)));
    }
    public void acceptRemote(NodeWork node,Change c) {
        if (!local.enabled() || local.observeOnly() || c==null || c.keepLink()!=null || "cloud".equals(c.mode())) return;
        var f=farms.lock(node.farmId()).orElseThrow();
        if (!f.generation.equals(node.generation()) || f.revision!=node.revision() || !"local".equals(f.authority) ||
                changes.existsById(c.id())) return;
        for (var row : pendingRows(f)) {
            if (row.requestedAt.isAfter(c.requestedAt()) || row.requestedAt.equals(c.requestedAt())) return;
            row.status="superseded";
        }
        var row=new FarmExecutionChangeEntity();
        row.id=c.id(); row.farmId=f.farmId; row.generation=f.generation; row.mode=c.mode(); row.baseRevision=f.revision;
        row.requestedAt=c.requestedAt(); row.applyAfter=c.applyAfter(); row.status="pending"; changes.save(row);
    }
    public Policy localPolicy(int id) {
        if (!local.enabled() || local.observeOnly()) return null;
        var f=farms.lock(id).orElseThrow();
        if (f.handoffId!=null || !canExecute(f) || "island".equals(f.standbyPhase)) return null;
        var inFlight=changes.findByFarmIdAndGenerationAndStatusOrderByRequestedAtDesc(id,f.generation,"applying");
        var candidates=inFlight.isEmpty() ? pendingRows(f) : inFlight;
        var c=candidates.stream().filter(a -> a.baseRevision==f.revision && !a.applyAfter.isAfter(clock.instant()) &&
                Set.of("autonomous","reliability").contains(a.mode)).findFirst().orElse(null);
        if (c==null) return null;
        if ("autonomous".equals(c.mode) && localGate(f)!=null) {
            var disabled=maintenanceBarrier.getParent().resolveSibling("requests").resolve("standby-disabled-"+id);
            try { java.nio.file.Files.writeString(disabled,f.generation.toString(),java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,java.nio.file.StandardOpenOption.SYNC); }
            catch (java.io.IOException e) { throw conflict("Служба координатора ещё не подтвердила автономный режим"); }
        }
        c.status="applying";
        var devices=targets.findByFarmId(id).stream().filter(t -> !t.localOnly || "autonomous".equals(c.mode))
                .map(t -> t.topicBase).filter(t -> t.startsWith("gh/dev/"))
                .map(t -> t.substring("gh/dev/".length())).toList();
        return new Policy(c.id,c.mode,f.revision+1,devices);
    }
    public void confirmed(int id,Policy p) {
        var f=farms.lock(id).orElseThrow();
        var c=changes.findById(p.id()).orElseThrow();
        if (!local.enabled() || !"local".equals(f.authority) || !"applying".equals(c.status) || !f.generation.equals(c.generation) ||
                c.farmId!=id || !c.mode.equals(p.mode()) || f.revision+1!=p.revision()) throw conflict("Режим уже изменился");
        c.status="applied"; f.mode=p.mode(); f.revision=p.revision(); f.acceptedChange=c.id; f.reportDue=true;
    }
    public boolean takeAutonomyReceipt(NodeWork node) {
        var f=farms.lock(node.farmId()).orElseThrow();
        if (!local.enabled() || !"autonomous".equals(f.mode) || !f.generation.equals(node.generation()) ||
                node.revision()!=f.revision || !f.reportDue) return false;
        f.reportDue=false; return true;
    }
    public boolean mayRun(int id) {
        if (local.observeOnly() || paused()) return false;
        return farms.findById(id).map(this::canExecute).orElse(!local.enabled());
    }
    public boolean localEnabled() { return local.enabled(); }
    public Instant recoveryRequested(int id,AuthenticatedUser user,Recovery request) {
        own(id,user,true);
        var f=record(id);
        if (local.enabled() || request==null || !request.oldExecutorDisconnected() || (!"local".equals(f.authority) && f.handoffId==null))
            throw conflict("Подтвердите отключение прежнего локального исполнителя от оборудования");
        return changes.findById(request.change()).filter(c -> c.farmId==id && c.generation.equals(f.generation) &&
                "cloud".equals(c.mode) && c.keepLink==null && "pending".equals(c.status) && !c.applyAfter.isAfter(clock.instant())).map(c->c.requestedAt)
                .orElseThrow(()->conflict("Сначала запланируйте возврат в облако"));
    }
    public Status recover(int id,AuthenticatedUser user,Recovery request) {
        recoveryRequested(id,user,request);
        var f=record(id);
        for (var c : pendingRows(f)) c.status=c.id.equals(request.change()) ? "applied" : "superseded";
        if (f.handoffId!=null) changes.findById(f.handoffId).ifPresent(c -> c.status="superseded");
        clearHandoff(f);
        f.authority="cloud"; f.mode="cloud"; f.revision++; f.acceptedChange=request.change();
        unlink(f);
        return view(f);
    }
    private void unlink(FarmExecutionEntity f) {
        f.generation=UUID.randomUUID(); f.linkHash=null; f.checkpoint=null; f.homeOrigin=null; f.lastContact=null;
        f.pairingCodeHash=null; f.pairingCodeUntil=null; f.homeSwitchCapable=false;
        f.settingsBase=null; f.settingsConflicts=null;
        f.standbyPhase=null; f.standbyUntil=null; f.standbySince=null; f.standbyWaterReady=false;
    }

    public boolean managedHandoffSupported() {
        return local.enabled() && !local.observeOnly() && java.nio.file.Files.isRegularFile(maintenanceBarrier.resolveSibling("managed-switch"));
    }

    public FarmExecutionEntity handoffAccess(int id,String token,HandoffRequest request) {
        if (local.enabled() || request==null || request.change()==null) throw conflict("Проверьте запрос передачи");
        return linked(id,token,request.generation());
    }

    public FarmExecutionChangeEntity handoffChange(FarmExecutionEntity f,HandoffRequest request) {
        return changes.findById(request.change()).filter(c -> Objects.equals(c.farmId,f.farmId) &&
                f.generation.equals(c.generation) && c.keepLink!=null && c.baseRevision==request.revision())
                .orElseThrow(() -> conflict("Запрос передачи отменён или изменился"));
    }

    public void claimHandoff(FarmExecutionEntity f,FarmExecutionChangeEntity change) {
        if (change.id.equals(f.handoffId) && "applying".equals(change.status)) return;
        boolean homeSource="cloud".equals(change.mode);
        if (f.handoffId!=null || leased(f) || f.revision!=change.baseRevision || !"pending".equals(change.status)
                || change.applyAfter.isAfter(clock.instant()) || !f.homeSwitchCapable ||
                (homeSource ? !"reliability".equals(f.mode) || !"local".equals(f.authority) || !"local".equals(f.standbyPhase)
                            : !"cloud".equals(f.authority) || !"parked".equals(f.standbyPhase)))
            throw conflict("Дождитесь готовности текущего исполнителя");
        f.handoffId=change.id; f.handoffAt=clock.instant(); change.status="applying";
    }

    public boolean handoffAlreadyFinished(FarmExecutionEntity f,FarmExecutionChangeEntity change) {
        return "applied".equals(change.status) && change.id.equals(f.acceptedChange) && f.revision==change.baseRevision+1;
    }

    public void requireHandoff(FarmExecutionEntity f,FarmExecutionChangeEntity change) {
        if (!change.id.equals(f.handoffId) || !"applying".equals(change.status) || f.revision!=change.baseRevision)
            throw conflict("Сначала начните передачу управления");
    }

    public Receipt handoffReceipt(FarmExecutionEntity f) {
        return new Receipt(f.generation,f.authority,f.mode,f.revision,f.lastContact,outstanding(f));
    }

    public Receipt completeHandoff(FarmExecutionEntity f,FarmExecutionChangeEntity change) {
        requireHandoff(f,change);
        UUID generation=f.generation;
        change.status="applied"; f.authority="cloud".equals(change.mode) ? "cloud" : "local";
        f.mode=change.mode; f.revision++; f.acceptedChange=change.id;
        finishHandoff(f);
        if (!change.keepLink) unlink(f);
        return new Receipt(generation,f.authority,f.mode,f.revision,f.lastContact,List.of());
    }

    public FarmExecutionEntity lockHomeHandoff(NodeWork node) {
        if (!managedHandoffSupported() || paused()) throw conflict("Ожидаем службу координатора");
        var f=farms.lock(node.farmId()).orElseThrow();
        if (!f.generation.equals(node.generation()) || f.revision!=node.revision() || f.nodeToken==null)
            throw conflict("Домашняя привязка изменилась");
        return f;
    }

    public void beginHomeHandoff(FarmExecutionEntity f,Change change) {
        if (change.id().equals(f.handoffId)) return;
        boolean homeSource="cloud".equals(change.mode());
        if (f.handoffId!=null || change.keepLink()==null || (homeSource ?
                !"reliability".equals(f.mode) || !"local".equals(localGate(f)) :
                !"cloud".equals(f.authority) || !"cloud".equals(localGate(f))))
            throw conflict("Ожидаем подтверждение маршрута координатора");
        f.handoffId=change.id(); f.handoffAt=clock.instant();
    }

    public HandoffWork homeHandoffWork(FarmExecutionEntity f,Change change) {
        if (!change.id().equals(f.handoffId)) throw conflict("Запрос передачи изменился");
        return new HandoffWork(f.handoffAt, f.handoffRoute!=null && f.handoffRoute.equals(localGate(f)) ? f.handoffRoute : null,
                registeredRoutes(f.farmId).stream().filter(t -> t.startsWith("gh/dev/")).map(t -> t.substring(7)).toList());
    }

    public void setHomeHandoffRoute(FarmExecutionEntity f,Change change,ObjectNode runtime) {
        if (!change.id().equals(f.handoffId)) throw conflict("Запрос передачи изменился");
        if (f.handoffRoute!=null) return;
        if ("reliability".equals(change.mode())) applyRuntime(f.farmId,runtime);
        f.handoffRoute="cloud".equals(change.mode()) ? "cloud" : "local";
    }

    public void confirmHomeHandoff(NodeWork node,Change change,Receipt receipt) {
        var f=lockHomeHandoff(node);
        if (!change.id().equals(f.handoffId) || !receipt.generation().equals(f.generation)
                || receipt.revision()!=f.revision+1 || !Objects.equals(f.handoffRoute,receipt.authority()) || !change.mode().equals(receipt.mode()))
            throw conflict("Сайт ещё не подтвердил нового исполнителя");
        finishLocalHandoff(f,receipt);
        if (!change.keepLink()) { f.nodeToken=null; f.linkHash=null; f.lastContact=null; }
    }

    public void retireHomeLink(NodeWork node) {
        if (!local.enabled()) return;
        var f=farms.lock(node.farmId()).orElseThrow();
        if (!f.generation.equals(node.generation()) || !("cloud".equals(f.authority) || "cloud".equals(f.handoffRoute))
                || !"cloud".equals(localGate(f))) return;
        f.authority="cloud"; f.mode="cloud"; f.nodeToken=null; f.linkHash=null; f.lastContact=null;
        clearHandoff(f);
    }

    private void finishLocalHandoff(FarmExecutionEntity f,Receipt receipt) {
        f.authority=receipt.authority(); f.mode=receipt.mode(); f.revision=receipt.revision();
        f.lastContact=clock.instant(); finishHandoff(f);
    }

    private void finishHandoff(FarmExecutionEntity f) {
        f.standbyPhase="cloud".equals(f.authority) ? "parked" : "local";
        f.standbySince=clock.instant(); f.standbyWaterReady=true; f.standbyUntil=null;
        clearHandoff(f);
    }

    private void clearHandoff(FarmExecutionEntity f) {
        f.handoffId=null; f.handoffAt=null; f.handoffRoute=null;
    }

    public void applyRuntime(int id,ObjectNode runtime) {
        if (runtime==null) throw conflict("Ожидаем журнал исполнения");
        var checkpoint=runtime.deepCopy();
        checkpoint.remove("localMergeSince");
        if (!farms.acceptRuntime(id,checkpoint.toString())) throw conflict("Ожидаем журнал исполнения");
    }

    public ObjectNode readRuntime(int id) {
        String checkpoint=farms.standbyRuntime(id);
        if (checkpoint.getBytes(StandardCharsets.UTF_8).length>handoffCheckpointLimit.toBytes())
            throw conflict("Журнал исполнения слишком велик для автоматической передачи");
        try { return (ObjectNode)gateReader.readTree(checkpoint); }
        catch (java.io.IOException e) { throw conflict("Не удалось прочитать журнал исполнения"); }
    }

    public FarmExecutionEntity configurationCloud(int id,String token,UUID generation) {
        var f=linked(id,token,generation);
        if (local.enabled() || !("local".equals(f.authority) && "reliability".equals(f.mode)
                || "cloud".equals(f.authority) && f.handoffId!=null)) throw conflict("Обмен сейчас выключен");
        return f;
    }

    public FarmExecutionEntity configurationHome(NodeWork node) {
        return "cloud".equals(node.authority()) ? lockHomeHandoff(node) : settingsLocal(node.farmId(),node.generation());
    }

    public boolean mayRunRule(String scope,Integer id) {
        return mayRunScope(scope,id,true);
    }
    public boolean mayRunScope(String scope, Integer id) {
        return mayRunScope(scope,id,false);
    }
    private boolean mayRunScope(String scope,Integer id,boolean rule) {
        if (!local.enabled() && !farms.existsByAuthorityNot("cloud")) return true;
        if (id==null || local.observeOnly() || paused()) return false;
        Integer farmId=switch(scope) {
            case "ROOM" -> id;
            case "BOX" -> boxes.findById(id).map(b -> b.getRoomId()).orElse(null);
            default -> null;
        };
        return farmId!=null && farms.findById(farmId).map(f -> canExecute(f)
                && (!rule || f.standbySince==null || !"reliability".equals(f.mode) || f.standbyWaterReady)).orElse(!local.enabled());
    }
    private boolean canExecute(FarmExecutionEntity f) {
        if (f.handoffId!=null) return false;
        if (local.enabled()) {
            String gate=localGate(f);
            return "local".equals(f.authority) && (gate==null || "local".equals(gate));
        }
        return "cloud".equals(f.authority) || leased(f);
    }
    private boolean tracksWater(FarmExecutionEntity f) {
        return f.standbyPhase!=null && ("reliability".equals(f.mode) || "parked".equals(f.standbyPhase));
    }
    public boolean requiresWaterIntent(String route) {
        return targets.findById(route).flatMap(t->farms.findById(t.farmId)).map(f ->
                tracksWater(f)).orElse(false);
    }
    public void waterIntent(WaterIntent intent,com.fasterxml.jackson.databind.ObjectMapper json) {
        var f=targets.findById(intent.route()).flatMap(t->farms.findById(t.farmId)).orElse(null);
        if (f==null || !tracksWater(f)) return;
        var payload=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(intent);
        payload.remove("boxIds");
        var zones=payload.putArray("zones");
        for (int box : intent.boxIds()) {
            boxes.findById(box).filter(b->b.getRoomId().equals(f.farmId) && b.getFarmLinkId()!=null).ifPresent(b -> {
                zones.add(b.getFarmLinkId().toString());
                if (intent.key()!=null && intent.key().startsWith("watering:"+box+":")) payload.put("keyZone",b.getFarmLinkId().toString());
            });
        }
        payload.put("phase","handover");
        String channel=intent.ieee()==null ? String.valueOf(intent.channel()) : intent.ieee()+"/"+intent.property();
        farms.saveWaterIntent(f.farmId,f.generation,intent.route(),channel,intent.start(),payload.toString());
    }
    public Instant latestTransfer(int farm) {
        return farms.findById(farm).filter(f -> "reliability".equals(f.mode)).map(f -> f.standbySince).orElse(null);
    }
    public WaterBoundary waterBoundary(String topic) {
        var farm=farms.lockTarget(topic).orElse(null);
        if (farm==null) return null;
        if (!canExecute(farm) || paused() || local.observeOnly()) throw conflict("Канал полива находится у другого исполнителя");
        if (farm.standbySince==null || !tracksWater(farm)) return null;
        if (!farm.standbyWaterReady) throw conflict("Для нового полива ожидается журнал последнего исполнителя");
        return new WaterBoundary(farm.standbySince,local.enabled() ? "local" : "cloud",farm.revision,leased(farm));
    }
    public boolean handles(String topic) {
        return !paused() && !local.observeOnly() && farms.findTarget(topic).map(this::canExecute).orElse(!local.enabled());
    }
    public void publish(String topic, Runnable action) {
        publish(topic,null,action);
    }
    public void publish(String topic,java.util.function.BooleanSupplier fallbackStop,Runnable action) {
        if (topic==null || local.observeOnly() || paused()) throw conflict("Исполнение на этом сервере остановлено");
        boolean allowed=farms.lockTarget(topic).map(f -> canExecute(f) || (fallbackStop!=null && !local.enabled()
                && "local".equals(f.authority) && "reliability".equals(f.mode) && fallbackStop.getAsBoolean())).orElse(!local.enabled());
        if (!allowed) throw conflict("Команды этому оборудованию передаёт другой исполнитель");
        action.run();
    }
    public void publishHandoffPolicy(String topic,String mode,long revision,String correlation,Runnable action) {
        var f=farms.lockTarget(topic).orElseThrow(()->conflict("Оборудование не привязано к передаваемой ферме"));
        boolean authorized=local.enabled()
                ? "cloud".equals(mode) && "local".equals(f.authority) && "reliability".equals(f.mode)
                    && "cloud".equals(f.handoffRoute) && "cloud".equals(localGate(f))
                : "reliability".equals(mode) && "cloud".equals(f.authority) && "cloud".equals(f.mode)
                    && "parked".equals(f.standbyPhase);
        if (!authorized || paused() || local.observeOnly() || f.handoffId==null || f.revision+1!=revision
                || !f.handoffId.toString().replace("-","").equals(correlation))
            throw conflict("Команда смены брокера не соответствует текущей передаче");
        action.run();
    }

    public void enroll(String topic,Runnable action) {
        if (local.enabled() || !farms.lockTarget(topic).map(f -> "fenced".equals(f.authority)).orElse(false))
            throw conflict("Сначала подготовьте передачу фермы на локальный сервер");
        action.run();
    }
}
