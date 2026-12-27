package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.contract.AutomationData.*;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.automation.contract.RuleData;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.automation.jpa.FarmExecutionRepository;
import ru.growerhub.backend.common.config.automation.RuleSettings;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.common.contract.DomainException;

/** Snimok tolko dlya chteniya. V tablitsy zapuskov i upravleniya dannye ne zapisivayutsya. */
@Service
public class FarmActivityService {
    private record Report(int owner, Instant until, Map<Integer,UUID> keys, Activity data) {}
    private final Map<Integer,Report> reports=new ConcurrentHashMap<>();
    private final FarmExecutionRepository farms;
    private final RuleService rules;
    private final RuleSettings settings;
    private final ObjectMapper json;
    private final Clock clock;
    private final Duration lifetime;

    public FarmActivityService(FarmExecutionRepository farms,RuleService rules,RuleSettings settings,ObjectMapper json,
            Clock clock,@Value("${deployment.local.exchange-period}") Duration period) {
        this.farms=farms; this.rules=rules; this.settings=settings; this.json=json;
        this.clock=clock; this.lifetime=period.multipliedBy(2);
    }

    private static boolean belongs(RuleData.Rule rule,int farm,Map<Integer,UUID> keys) {
        var d=rule.definition();
        return "ROOM".equals(d.scopeType()) ? Objects.equals(d.scopeId(),farm)
                : "BOX".equals(d.scopeType()) && keys.containsKey(d.scopeId());
    }

    private UUID tag(List<RuleData.Run> events) {
        try { return UUID.nameUUIDFromBytes(json.writeValueAsBytes(events)); }
        catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    private ActivityPart part(List<ScenarioState> states,List<ActionLog> actions,List<ResourceBinding> slots) {
        var roles=new HashMap<Integer,String>();
        for (var slot:slots) roles.put(slot.id(),slot.role());
        return new ActivityPart(states,actions,roles);
    }

    public Activity snapshot(FarmExecutionEntity f,Map<Integer,UUID> keys,AuthenticatedUser owner,UserFarm farm,
                             ActivityReceipt receipt) {
        var zones=new HashMap<UUID,ActivityPart>();
        for (var box:farm.greenhouses()) if (keys.containsKey(box.id()))
            zones.put(keys.get(box.id()),part(box.states(),box.lastActions(),box.slots()));
        var traces=new HashMap<UUID,RuleActivity>();
        for (var rule:rules.list(owner)) {
            if (!belongs(rule,f.farmId,keys)) continue;
            var events=rules.history(rule.id(),owner);
            var tag=tag(events);
            boolean known=receipt!=null && tag.equals(receipt.tags().get(rule.id()));
            traces.put(rule.id(),new RuleActivity(rule.revision(),rule.reason(),tag,known ? null : events));
        }
        return new Activity(f.generation,f.revision,f.standbyEpoch,part(farm.states(),farm.lastActions(),farm.slots()),zones,traces);
    }

    private static DomainException invalid() {
        return new DomainException("bad_request","Проверьте состояние сценариев");
    }

    private static ActivityPart checked(ActivityPart part) {
        if (part==null || part.states()==null || part.actions()==null || part.roles()==null ||
                part.actions().size()>20 || part.states().size()>16 ||
                part.states().stream().anyMatch(s->s==null || s.scenarioType()==null || s.status()==null) ||
                part.actions().stream().anyMatch(a->a==null || a.createdAt()==null)) throw invalid();
        return part;
    }

    public ActivityReceipt accept(FarmExecutionEntity f,Map<Integer,UUID> keys,AuthenticatedUser owner,Activity data) {
        if (f.standbyEpoch!=data.epoch() || !f.generation.equals(data.generation()) || f.revision!=data.revision()
                || data.zones()==null || data.rules()==null || data.rules().size()>settings.maximum()) throw invalid();
        var previous=reports.get(f.farmId);
        var traces=new HashMap<UUID,RuleActivity>();
        var confirmed=new HashMap<UUID,UUID>();
        for (var rule:rules.list(owner)) {
            var trace=data.rules().get(rule.id());
            if (trace==null || !belongs(rule,f.farmId,keys) || trace.revision()!=rule.revision() || trace.tag()==null) continue;
            var events=trace.events();
            if (events==null) {
                if (previous==null || !same(previous,owner.id(),f)) continue;
                var saved=previous.data().rules().get(rule.id());
                if (saved==null || !trace.tag().equals(saved.tag())) continue;
                events=saved.events();
            }
            if (events.size()>settings.historyLimit() || events.stream().anyMatch(e->e==null || e.id()==null ||
                    e.startedAt()==null || e.status()==null)) throw invalid();
            traces.put(rule.id(),new RuleActivity(trace.revision(),trace.reason(),trace.tag(),List.copyOf(events)));
            confirmed.put(rule.id(),trace.tag());
        }
        var zones=new HashMap<UUID,ActivityPart>();
        for (var key:keys.values()) if (data.zones().containsKey(key)) zones.put(key,checked(data.zones().get(key)));
        var snapshot=new Activity(f.generation,f.revision,f.standbyEpoch,checked(data.room()),zones,traces);
        reports.put(f.farmId,new Report(owner.id(),clock.instant().plus(lifetime),Map.copyOf(keys),snapshot));
        return new ActivityReceipt(confirmed);
    }

    private static boolean same(Report r,int owner,FarmExecutionEntity f) {
        return f!=null && r.owner()==owner && r.data().generation().equals(f.generation) &&
                r.data().revision()==f.revision && r.data().epoch()==f.standbyEpoch && "local".equals(f.authority) &&
                "reliability".equals(f.mode) && f.handoffId==null && (f.standbyPhase==null || "local".equals(f.standbyPhase));
    }

    private Report current(int farm,int owner) {
        var r=reports.get(farm);
        if (r==null || r.owner()!=owner) return null;
        if (clock.instant().isBefore(r.until()) && same(r,owner,farms.findById(farm).orElse(null))) return r;
        reports.remove(farm,r);
        return null;
    }

    public RuleActivity trace(int owner,RuleData.Rule rule) {
        for (var entry:reports.entrySet()) {
            var r=entry.getValue();
            if (r.owner()!=owner || !r.data().rules().containsKey(rule.id()) || !belongs(rule,entry.getKey(),r.keys())) continue;
            var trace=r.data().rules().get(rule.id());
            if (trace.revision()==rule.revision() && current(entry.getKey(),owner)==r) return trace;
        }
        return null;
    }

    private static List<ScenarioState> states(ActivityPart p,String type,int id) {
        return p.states().stream().map(s->new ScenarioState(s.id(),type,id,s.scenarioType(),s.status(),s.unavailableReason(),
                s.lastEvaluatedAt(),s.lastActionAt(),s.acRequestActive(),s.acControlStatus(),s.acNextTransitionAt(),
                s.manualPauseUntil(),s.runtime(),s.updatedAt())).toList();
    }

    private static List<ActionLog> actions(ActivityPart p,String type,int id,List<ResourceBinding> slots) {
        return p.actions().stream().map(a->{
            var role=a.resourceBindingId()==null ? null : p.roles().get(a.resourceBindingId());
            var matches=slots.stream().filter(s->role!=null && role.equals(s.role())).toList();
            return new ActionLog(a.id(),type,id,a.scenarioType(),matches.size()==1 ? matches.getFirst().id() : null,
                    a.action(),a.reason(),a.result(),a.durationS(),a.createdAt());
        }).toList();
    }

    public FarmsOverview display(FarmsOverview source,int owner) {
        if (source.farms().stream().noneMatch(f->reports.containsKey(f.id()))) return source;
        var result=new ArrayList<UserFarm>();
        var logs=new ArrayList<ActionLog>();
        for (var farm:source.farms()) {
            var r=current(farm.id(),owner);
            var boxes=new ArrayList<Greenhouse>();
            for (var b:farm.greenhouses()) {
                var p=r==null ? null : r.data().zones().get(r.keys().get(b.id()));
                if (p!=null) b=new Greenhouse(b.id(),b.farmId(),b.name(),b.enabled(),b.plants(),b.slots(),b.scenarios(),
                        states(p,"BOX",b.id()),b.readiness(),actions(p,"BOX",b.id(),b.slots()),b.createdAt(),b.updatedAt());
                boxes.add(b);
                logs.addAll(b.lastActions());
            }
            if (r!=null) {
                var p=r.data().room();
                farm=new UserFarm(farm.id(),farm.name(),farm.enabled(),farm.weatherLocation(),farm.slots(),farm.scenarios(),
                        states(p,"ROOM",farm.id()),boxes,actions(p,"ROOM",farm.id(),farm.slots()),farm.createdAt(),farm.updatedAt());
            }
            result.add(farm);
            logs.addAll(farm.lastActions());
        }
        return new FarmsOverview(result,source.resourceCatalog(),logs.stream().sorted(Comparator.comparing(ActionLog::createdAt)
                .reversed()).limit(20).toList(),source.settings());
    }
}
