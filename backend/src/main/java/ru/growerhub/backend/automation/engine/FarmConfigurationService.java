package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.automation.contract.AutomationData.*;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.automation.contract.RuleData;
import ru.growerhub.backend.automation.contract.WeatherForecastData;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.common.contract.*;

@Service
public class FarmConfigurationService {
    private final ObjectMapper json;
    private final ObjectProvider<AutomationFacade> api;

    private final ControlService controls;
    private final FarmConfigurationTopology topology;

    public FarmConfigurationService(ObjectMapper json,ObjectProvider<AutomationFacade> api,ControlService controls,FarmConfigurationTopology topology) {
        this.topology=topology;
        this.controls=controls;
        this.json=json;
        this.api=api;
    }
    private ObjectNode read(String raw) {
        if (raw==null) return json.createObjectNode();
        try { return (ObjectNode)json.readTree(raw); }
        catch (java.io.IOException e) { throw new IllegalStateException("Invalid stored farm settings",e); }
    }
    private DomainException invalid() { return new DomainException("conflict","Изменился состав фермы. Проверьте настройки обеих сторон"); }
    private ObjectNode snapshot(int farmId,AuthenticatedUser owner) {
        var farm=api.getObject().getFarmsOverview(owner).farms().stream().filter(f->f.id()==farmId).findFirst().orElseThrow(this::invalid);
        var root=json.createObjectNode();
        root.putObject("farm").put("name",farm.name()).put("enabled",farm.enabled()).set("weather",json.valueToTree(farm.weatherLocation()));
        var policies=root.putObject("policies");
        java.util.stream.Stream.concat(farm.slots().stream(),farm.greenhouses().stream().flatMap(box->box.slots().stream())).forEach(slot->{
            var policy=controls.settingsPolicy(slot);
            if (policy!=null) policies.putObject(slot.id().toString()).put("binding",policy.bindingToken())
                    .put("baseline",policy.baseline()).put("emergency",policy.emergency());
        });
        var boxes=root.putObject("greenhouses");
        var scenarios=root.putObject("scenarios");
        addScenarios(scenarios,farm.scenarios());
        var attached=new HashSet<Integer>();
        for (var box : farm.greenhouses()) {
            attached.add(box.id());
            var row=boxes.putObject(box.id().toString());
            row.put("name",box.name()).put("enabled",box.enabled());
            var rates=row.putObject("plants");
            for (var plant:box.plants()) rates.set(plant.id().toString(),json.valueToTree(plant.rateMlPerHour()));
            addScenarios(scenarios,box.scenarios());
        }
        var rules=root.putObject("rules");
        for (var rule:api.getObject().listRules(owner)) {
            var d=rule.definition();
            if ("ROOM".equals(d.scopeType()) ? d.scopeId()!=farmId : !"BOX".equals(d.scopeType()) || !attached.contains(d.scopeId())) continue;
            rules.putObject(rule.id().toString()).put("enabled",rule.enabled()).set("definition",json.valueToTree(d));
        }
        return root;
    }
    private void addScenarios(ObjectNode result,List<ScenarioConfig> scenarios) {
        for (var s:scenarios) {
            var key=s.scopeType()+":"+s.scopeId()+":"+s.scenarioType();
            var settings=json.<ObjectNode>valueToTree(s.config());
            settings.remove(List.of("calibration_request","calibration_binding_key","calibration_confirmed_at"));
            result.putObject(key).put("enabled",s.enabled()).set("config",settings);
        }
    }
    private static Set<String> keys(JsonNode node) {
        var keys=new TreeSet<String>(); node.fieldNames().forEachRemaining(keys::add); return keys;
    }
    private void named(JsonNode item) {
        if (!item.isObject() || !item.path("name").isTextual() || item.path("name").textValue().isBlank()
                || !item.path("enabled").isBoolean()) throw invalid();
    }
    private void apply(int id,AuthenticatedUser owner,ObjectNode current,ObjectNode desired) {
        if (desired.equals(current)) return;
        var facade=api.getObject();
        if (!keys(desired).equals(keys(current))) throw invalid();
        var farm=desired.path("farm");
        named(farm);
        if (!farm.has("weather")) throw invalid();
        var previous=current.path("farm");
        if (!farm.path("name").equals(previous.path("name")) || !farm.path("enabled").equals(previous.path("enabled")))
            facade.updateUserFarm(owner,id,new SaveRoomRequest(farm.get("name").textValue(),farm.get("enabled").booleanValue()));
        if (!farm.path("weather").equals(previous.path("weather")))
            facade.updateFarmWeatherLocation(owner,id,json.convertValue(farm.get("weather"),WeatherForecastData.Location.class));
        var boxes=current.path("greenhouses");
        if (!keys(boxes).equals(keys(desired.path("greenhouses")))) throw invalid();
        for (var key:keys(boxes)) {
            var before=boxes.get(key); var after=desired.path("greenhouses").get(key); int box=Integer.parseInt(key);
            named(after);
            if (!after.path("plants").isObject()) throw invalid();
            if (!before.path("name").equals(after.path("name")) || !before.path("enabled").equals(after.path("enabled")))
                facade.updateGreenhouse(owner,box,new SaveGreenhouseRequest(id,after.get("name").textValue(),after.get("enabled").booleanValue()));
            if (!before.path("plants").equals(after.path("plants"))) {
                if (!keys(before.path("plants")).equals(keys(after.path("plants")))) throw invalid();
                var entries=new ArrayList<BoxPlantRequest>();
                for (var plant:keys(after.path("plants"))) {
                    var value=after.path("plants").get(plant);
                    if (!value.isNull() && (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue()<0)) throw invalid();
                    entries.add(new BoxPlantRequest(Integer.valueOf(plant),value.isNull()?null:value.intValue()));
                }
                facade.replaceGreenhousePlants(owner,box,new SavePlantsRequest(entries,null));
            }
        }
        var scenarios=desired.path("scenarios");
        if (!keys(scenarios).equals(keys(current.path("scenarios")))) throw invalid();
        for (var key:keys(scenarios)) {
            var next=scenarios.get(key);
            if (next.equals(current.path("scenarios").get(key))) continue;
            if (!next.path("config").isObject() || !next.path("enabled").isBoolean()) throw invalid();
            String[] parts=key.split(":",3);
            var values=json.convertValue(next.get("config"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
            var request=new SaveScenariosRequest(List.of(new ScenarioConfigRequest(parts[2],next.get("enabled").booleanValue(),values)));
            if ("ROOM".equals(parts[0])) facade.replaceUserFarmScenarios(owner,id,request);
            else facade.replaceGreenhouseScenarios(owner,Integer.parseInt(parts[1]),request);
        }
        var policies=desired.path("policies");
        if (!policies.isObject() || !keys(policies).equals(keys(current.path("policies")))) throw invalid();
        for (var key:keys(policies)) {
            var next=policies.get(key);
            var before=current.path("policies").get(key);
            if (next.equals(before)) continue;
            if (!next.path("binding").equals(before.path("binding")) || !next.path("baseline").isTextual()
                    || !next.path("emergency").isTextual()) throw invalid();
            int resource=Integer.parseInt(key);
            var policy=controls.get(resource,owner).policy();
            controls.savePolicy(resource,new ru.growerhub.backend.automation.contract.ControlData.Policy(
                    policy.revision(),policy.bindingToken(),next.get("baseline").textValue(),next.get("emergency").textValue()),owner);
        }
        var rules=desired.path("rules");
        if (!rules.isObject()) throw invalid();
        if (!keys(rules).containsAll(keys(current.path("rules")))) throw invalid();
        for (var key:keys(rules)) {
            var next=rules.get(key);
            if (next.equals(current.path("rules").get(key))) continue;
            if (!next.path("definition").isObject() || !next.path("enabled").isBoolean() || !key.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")) throw invalid();
            var definition=json.convertValue(next.get("definition"),RuleData.Definition.class);
            if (!("ROOM".equals(definition.scopeType()) && Objects.equals(definition.scopeId(),id)) &&
                    !("BOX".equals(definition.scopeType()) && boxes.has(String.valueOf(definition.scopeId())))) throw invalid();
            UUID ruleId=UUID.fromString(key);
            if (!current.path("rules").has(key)) facade.addLinkedRule(ruleId,new RuleData.Save(null,next.get("enabled").booleanValue(),definition),owner);
            else {
                var rule=facade.getRule(ruleId,owner);
                facade.saveRule(ruleId,new RuleData.Save(rule.revision(),next.get("enabled").booleanValue(),definition),owner);
            }
        }
    }
    private ObjectNode snapshot(int id,AuthenticatedUser owner,boolean linked) {
        var current=snapshot(id,owner);
        return linked ? topology.translate(current,topology.index(id,owner),true,null) : current;
    }
    private void applyVersion(int id,AuthenticatedUser owner,ObjectNode current,ObjectNode desired) {
        if (current.equals(desired)) return;
        if (!current.has("slots")) { apply(id,owner,current,desired); return; }
        if (!keys(current).equals(keys(desired))) throw invalid();
        var index=topology.index(id,owner);
        var oldScenarios=current.path("scenarios");
        for (String key:keys(desired.path("scenarios"))) {
            var next=desired.path("scenarios").get(key);
            if (!oldScenarios.path(key).path("enabled").asBoolean() || !next.path("enabled").isBoolean() || next.get("enabled").asBoolean()) continue;
            var parts=key.split(":",3);
            var cfg=json.convertValue(next.get("config"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){});
            var change=new SaveScenariosRequest(List.of(new ScenarioConfigRequest(parts[2],false,cfg)));
            if ("ROOM".equals(parts[0]) && String.valueOf(id).equals(parts[1])) api.getObject().replaceUserFarmScenarios(owner,id,change);
            else if ("BOX".equals(parts[0])) api.getObject().replaceGreenhouseScenarios(owner,index.zoneId(parts[1]),change);
            else throw invalid();
        }
        topology.apply(id,owner,current,desired,index);
        var actual=snapshot(id,owner);
        var resulting=topology.index(id,owner);
        apply(id,owner,actual,topology.translate(desired,resulting,false,actual));
    }
    public SettingsExchange outgoing(FarmExecutionEntity f,AuthenticatedUser owner) { return outgoing(f,owner,false); }
    public SettingsExchange outgoing(FarmExecutionEntity f,AuthenticatedUser owner,boolean supported) {
        var base=read(f.settingsBase);
        boolean extended=base.has("slots") || supported && read(f.settingsConflicts).isEmpty();
        var current=snapshot(f.farmId,owner,extended);
        if (f.settingsBase==null) base=current.deepCopy();
        else if (extended && !base.has("slots")) {
            base=topology.translate(base,topology.index(f.farmId,owner),true,null);
            base.putObject("slots");
            base.putObject("plantCards");
        }
        if (!base.toString().equals(f.settingsBase)) f.settingsBase=base.toString();
        return new SettingsExchange(f.generation,base,current);
    }
    public SettingsReceipt accept(FarmExecutionEntity f,AuthenticatedUser owner,SettingsExchange req) {
        if (req.base()==null || req.current()==null || req.current().toString().length()>524288 || req.base().toString().length()>524288) throw invalid();
        var current=snapshot(f.farmId,owner,req.current().has("slots"));
        if ("cloud".equals(f.authority) && f.handoffId!=null) {
            f.settingsBase=current.toString();
            f.settingsConflicts=null;
            return new SettingsReceipt(f.generation,current,current,json.createObjectNode());
        }
        var base=req.base().deepCopy();
        var decisions=read(f.settingsConflicts);
        var remembered=json.createObjectNode();
        for (var path:keys(decisions)) {
            var prior=decisions.get(path);
            if (!prior.path("preferCloud").asBoolean()) continue;
            var pointer=com.fasterxml.jackson.core.JsonPointer.compile(path);
            if (!req.current().at(pointer).equals(prior.path("local")) || !current.at(pointer).equals(prior.path("cloud"))) continue;
            var parent=base.withObject(pointer.head());
            if (prior.has("local")) parent.set(pointer.last().getMatchingProperty(),prior.get("local"));
            else parent.remove(pointer.last().getMatchingProperty());
            remembered.set(path,prior);
        }
        var result=FarmSettingsMerge.merge(base,current,req.current());
        applyVersion(f.farmId,owner,current,result.cloud());
        if (!result.agreed().toString().equals(f.settingsBase)) f.settingsBase=result.agreed().toString();
        String issues=result.conflicts().deepCopy().setAll(remembered).toString();
        if (!issues.equals(f.settingsConflicts)) f.settingsConflicts=issues;
        return new SettingsReceipt(f.generation,result.local(),result.agreed(),result.conflicts());
    }
    public boolean received(FarmExecutionEntity f,AuthenticatedUser owner,SettingsExchange sent,SettingsReceipt receipt) {
        if (!f.generation.equals(receipt.generation()) || !read(f.settingsBase).equals(sent.base())) return false;
        var current=snapshot(f.farmId,owner,sent.current().has("slots"));
        if (!current.equals(sent.current())) return false;
        applyVersion(f.farmId,owner,current,receipt.changes());
        f.settingsBase=receipt.baseline().toString();
        f.settingsConflicts=receipt.conflicts().toString();
        return true;
    }
    public boolean agreedForHandoff(FarmExecutionEntity f,AuthenticatedUser owner) {
        var base=read(f.settingsBase);
        return read(f.settingsConflicts).isEmpty() && base.has("slots") && snapshot(f.farmId,owner,true).equals(base);
    }
    public ObjectNode conflicts(FarmExecutionEntity f) { return read(f.settingsConflicts); }
    public ObjectNode resolve(FarmExecutionEntity f,AuthenticatedUser owner,Resolution request,boolean local) {
        var conflicts=read(f.settingsConflicts);
        if (request==null || request.path()==null || !conflicts.has(request.path()) ||
                !conflicts.get(request.path()).equals(request.expected())) throw invalid();
        var current=snapshot(f.farmId,owner,read(f.settingsBase).has("slots"));
        var here=local?"local":"cloud";
        var pointer=com.fasterxml.jackson.core.JsonPointer.compile(request.path());
        if (!current.at(pointer).equals(request.expected().path(here))) throw invalid();
        var desired=current.deepCopy();
        var selected=request.expected().path(request.useLocal()?"local":"cloud");
        var parent=(ObjectNode)desired.at(pointer.head());
        String key=pointer.last().getMatchingProperty();
        if (selected.isMissingNode()) parent.remove(key); else parent.set(key,selected);
        applyVersion(f.farmId,owner,current,desired);
        if (local) {
            var base=read(f.settingsBase);
            var other=request.expected().path("cloud");
            var baseParent=base.withObject(pointer.head());
            if (other.isMissingNode()) baseParent.remove(key); else baseParent.set(key,other);
            f.settingsBase=base.toString();
        } else if (!request.useLocal()) {
            // Reshenie oblaka budet peredano pri sledujuschem obmene.
            conflicts.withObjectProperty(request.path()).put("preferCloud",true);
            f.settingsConflicts=conflicts.toString();
            return conflicts;
        }
        conflicts.remove(request.path()); f.settingsConflicts=conflicts.toString(); return conflicts;
    }
}
