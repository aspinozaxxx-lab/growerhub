package ru.growerhub.backend.automation.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.automation.contract.AutomationData.*;
import ru.growerhub.backend.automation.jpa.AutomationBoxRepository;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.plant.PlantFacade;
import ru.growerhub.backend.zigbee.ZigbeeFacade;

@Service
public class FarmConfigurationTopology {
    private final ObjectMapper json;
    private final ObjectProvider<AutomationFacade> automation;
    private final AutomationBoxRepository boxes;
    private final ru.growerhub.backend.automation.jpa.AutomationBoxPlantRepository placements;
    private final PlantFacade plants;
    private final ZigbeeFacade zigbee;
    private final FarmExecutionService execution;

    public FarmConfigurationTopology(ObjectMapper json,ObjectProvider<AutomationFacade> automation,AutomationBoxRepository boxes,
            PlantFacade plants,ZigbeeFacade zigbee,FarmExecutionService execution,
            ru.growerhub.backend.automation.jpa.AutomationBoxPlantRepository placements) {
        this.placements=placements;
        this.json=json; this.automation=automation; this.boxes=boxes; this.plants=plants; this.zigbee=zigbee; this.execution=execution;
    }
    private static DomainException invalid() { return new DomainException("conflict","Проверьте состав фермы и назначения оборудования"); }
    private static Set<String> keys(JsonNode node) {
        var result=new TreeSet<String>(); node.fieldNames().forEachRemaining(result::add); return result;
    }

    private static class Ids {
        final Map<Integer,String> keys=new HashMap<>();
        final Map<String,Integer> ids=new HashMap<>();
        void put(int id,String key) {
            var prior=ids.putIfAbsent(key,id);
            if (prior!=null && prior!=id) throw invalid();
            keys.put(id,key);
        }
        String wire(String id) { return keys.getOrDefault(Integer.valueOf(id),"missing:"+id); }
        int local(String key) {
            if (key.startsWith("missing:")) throw invalid();
            var id=ids.get(key); if (id==null) throw invalid(); return id;
        }
    }

    final class Index {
        final Ids zones=new Ids(), resources=new Ids(), members=new Ids(), sensors=new Ids(), pumps=new Ids();
        final ObjectNode slots=json.createObjectNode(), cards=json.createObjectNode();
        final Map<String,String> physicalRoutes=new HashMap<>();
        final int farmId;
        final AuthenticatedUser owner;

        Index(int farmId,AuthenticatedUser owner) {
            this.farmId=farmId; this.owner=owner;
            var overview=automation.getObject().getFarmsOverview(owner);
            var f=overview.farms().stream().filter(x->x.id()==farmId).findFirst().orElseThrow(FarmConfigurationTopology::invalid);
            for (var b:boxes.findAllByRoom_IdOrderByNameAscIdAsc(farmId)) {
                // SQL peredachi upravleniya dolzhen videt tot zhe klyuch, chto i obmen nastroek.
                var key=b.getFarmLinkId();
                b.setFarmLinkId(key);
                zones.put(b.getId(),key.toString());
            }
            for (var d:overview.resourceCatalog().nativeDevices()) {
                for (var s:d.sensors()) {
                    String k=d.deviceId()+"/"+s.type()+"/"+s.channel();
                    sensors.put(s.id(),k); physicalRoutes.put(k,"gh/dev/"+d.deviceId());
                }
                for (var p:d.pumps()) {
                    String k=d.deviceId()+"/pump/"+p.channel();
                    pumps.put(p.id(),k); physicalRoutes.put(k,"gh/dev/"+d.deviceId());
                }
            }
            bindings("farm",f.slots());
            for (var box:f.greenhouses()) {
                bindings(zones.wire(box.id().toString()),box.slots());
                for (var p:box.plants()) {
                    var card=plants.farmPlant(p.id(),owner);
                    members.put(p.id(),card.key().toString());
                    cards.set(card.key().toString(),json.valueToTree(card));
                }
            }
        }
        int zoneId(String key) { return zones.local(key); }
        void bindings(String scope,List<ResourceBinding> bindings) {
            var entries=slots.putObject(scope);
            for (var r:bindings) {
                var request=new ResourceBindingRequest(r.role(),r.sourceType(),r.nativeSensorId(),r.nativePumpId(),r.zigbeeCoordinatorId(),
                        r.zigbeeIeeeAddress(),r.zigbeeProperty(),r.commandProperty(),r.onValue(),r.offValue());
                ObjectNode value=json.valueToTree(request);
                if (r.nativeSensorId()!=null) value.put("native_sensor_id",sensors.wire(r.nativeSensorId().toString()));
                if (r.nativePumpId()!=null) value.put("native_pump_id",pumps.wire(r.nativePumpId().toString()));
                entries.set(r.role(),value);
                resources.put(r.id(),scope+"/"+r.role()+"/"+UUID.nameUUIDFromBytes(value.toString().getBytes(StandardCharsets.UTF_8)));
            }
        }
        ResourceBindingRequest slot(String role,JsonNode raw) {
            if (!raw.isObject() || !role.equals(raw.path("role").asText())) throw invalid();
            ObjectNode value=raw.deepCopy();
            String route;
            if (value.hasNonNull("native_sensor_id")) {
                var key=value.get("native_sensor_id").asText(); route=physicalRoutes.get(key);
                value.put("native_sensor_id",sensors.local(key));
            } else if (value.hasNonNull("native_pump_id")) {
                var key=value.get("native_pump_id").asText(); route=physicalRoutes.get(key);
                value.put("native_pump_id",pumps.local(key));
            } else {
                var id=UUID.fromString(value.path("zigbee_coordinator_id").asText());
                route=zigbee.getCoordinator(owner,id).baseTopic();
            }
            if (route==null) throw invalid();
            execution.sharedTarget(farmId,route);
            return json.convertValue(value,ResourceBindingRequest.class);
        }
        void replaceSlots(String scope,ObjectNode entries) {
            var values=keys(entries).stream().map(role->slot(role,entries.get(role))).toList();
            var request=new SaveZoneSlotsRequest(values,false);
            if ("farm".equals(scope)) automation.getObject().replaceUserFarmSlots(owner,farmId,request);
            else automation.getObject().replaceGreenhouseSlots(owner,zones.local(scope),request);
        }
    }
    Index index(int farm,AuthenticatedUser owner) { return new Index(farm,owner); }

    private ObjectNode remap(JsonNode source,java.util.function.Function<String,String> key) {
        var result=json.createObjectNode();
        for (String k:keys(source)) result.set(key.apply(k),source.get(k).deepCopy());
        return result;
    }
    private void ruleRefs(JsonNode n,Ids resources,boolean encode) {
        if (n.isObject()) {
            var obj=(ObjectNode)n;
            if (obj.hasNonNull("resourceId")) {
                if (encode) obj.put("resourceId",resources.wire(obj.get("resourceId").asText()));
                else obj.put("resourceId",resources.local(obj.get("resourceId").asText()));
            }
        }
        if (n.isContainerNode()) n.forEach(child->ruleRefs(child,resources,encode));
    }
    ObjectNode translate(ObjectNode source, Index index,boolean encode,ObjectNode localCurrent) {
        var result=source.deepCopy();
        var zone=(java.util.function.Function<String,String>)(k->encode ? index.zones.wire(k) : String.valueOf(index.zones.local(k)));
        var member=(java.util.function.Function<String,String>)(k->encode ? index.members.wire(k) : String.valueOf(index.members.local(k)));
        var converted=remap(source.path("greenhouses"),zone);
        converted.forEach(row->((ObjectNode)row).set("plants",remap(row.path("plants"),member)));
        result.set("greenhouses",converted);
        result.set("scenarios",remap(source.path("scenarios"),key->{
            if (!key.startsWith("BOX:")) return key;
            int last=key.lastIndexOf(':'); return "BOX:"+zone.apply(key.substring(4,last))+key.substring(last);
        }));
        var policies=result.putObject("policies");
        for (var k:keys(source.path("policies"))) {
            var value=(ObjectNode)source.path("policies").get(k).deepCopy();
            if (encode) {
                value.remove("binding");
                policies.set(index.resources.wire(k),value);
            } else {
                String id=String.valueOf(index.resources.local(k));
                var token=localCurrent.path("policies").path(id).get("binding");
                if (token==null) throw invalid();
                value.set("binding",token);
                policies.set(id,value);
            }
        }
        for (String id:keys(result.path("rules"))) {
            var row=(ObjectNode)result.path("rules").get(id);
            var d=(ObjectNode)row.get("definition");
            if (!encode && localCurrent.path("rules").path(id).has("definition")) {
                var old=(ObjectNode)localCurrent.path("rules").path(id).get("definition");
                var known=old.deepCopy();
                if ("BOX".equals(known.path("scopeType").asText()))
                    known.put("scopeId",index.zones.wire(known.path("scopeId").asText()));
                ruleRefs(known,index.resources,true);
                if (known.equals(d)) {
                    row.set("definition",old.deepCopy());
                    continue;
                }
            }
            if ("BOX".equals(d.path("scopeType").asText())) {
                if (encode) d.put("scopeId",zone.apply(d.path("scopeId").asText()));
                else d.put("scopeId",index.zones.local(d.path("scopeId").asText()));
            }
            ruleRefs(d,index.resources,encode);
        }
        if (encode) {
            result.set("slots",index.slots); result.set("plantCards",index.cards);
        } else result.remove(List.of("slots","plantCards"));
        return result;
    }

    void apply(int farmId,AuthenticatedUser owner,ObjectNode before,ObjectNode desired,Index index) {
        var api=automation.getObject();
        var wanted=desired.path("greenhouses"); var old=before.path("greenhouses");
        if (!wanted.isObject() || !desired.path("slots").isObject() || !desired.path("plantCards").isObject()) throw invalid();
        var scopes=keys(wanted); scopes.add("farm");
        if (!scopes.equals(keys(desired.path("slots")))) throw invalid();
        for (String zone:keys(wanted)) if (!old.has(zone)) {
            var row=wanted.get(zone);
            if (!row.path("name").isTextual() || !row.path("enabled").isBoolean()) throw invalid();
            var key=UUID.fromString(zone);
            index.zones.put(api.createLinkedGreenhouse(owner,farmId,key,row.get("name").asText(),row.get("enabled").asBoolean()),zone);
        }
        for (var k:keys(desired.path("plantCards"))) {
            if (before.path("plantCards").path(k).equals(desired.path("plantCards").get(k))) continue;
            var card=json.convertValue(desired.path("plantCards").get(k),PlantFacade.FarmPlant.class);
            if (!k.equals(card.key().toString()) || keys(wanted).stream().noneMatch(z->wanted.get(z).path("plants").has(k))) throw invalid();
            int id=plants.acceptFarmPlant(card,owner);
            if (placements.findByPlantId(id).filter(p->!Objects.equals(p.getBox().getRoomId(),farmId)).isPresent()) throw invalid();
            index.members.put(id,k);
        }
        for (String scope:keys(old)) if (!wanted.has(scope)) api.deleteGreenhouse(owner,index.zones.local(scope));
        for (String scope:keys(wanted)) {
            var previous=old.path(scope).path("plants"); var next=wanted.get(scope).path("plants");
            if (!next.isObject()) throw invalid();
            if (keys(previous).stream().anyMatch(k->!next.has(k))) {
                var keep=keys(previous).stream().filter(next::has).map(k->plant(index,k,previous.get(k))).toList();
                api.replaceGreenhousePlants(owner,index.zones.local(scope),new SavePlantsRequest(keep,null));
            }
        }
        for (String scope:keys(wanted)) {
            var next=wanted.get(scope).path("plants");
            if (next.equals(old.path(scope).path("plants")) || next.isEmpty()) continue;
            api.replaceGreenhousePlants(owner,index.zones.local(scope),new SavePlantsRequest(keys(next).stream().map(k->plant(index,k,next.get(k))).toList(),null));
        }
        var original=before.path("slots"); var finalSlots=desired.path("slots");
        for (String scope:scopes) {
            var next=finalSlots.get(scope);
            if (!next.isObject()) throw invalid();
            var previous=original.path(scope);
            if (!previous.isObject() || previous.equals(next)) continue;
            var keep=(ObjectNode)previous.deepCopy();
            for (String role:keys(previous)) if (!previous.get(role).equals(next.get(role)) &&
                    scopes.stream().filter(s->!scope.equals(s)).anyMatch(s->keys(finalSlots.path(s)).stream()
                            .anyMatch(r->samePhysical(previous.get(role),finalSlots.path(s).get(r))))) keep.remove(role);
            if (!keep.equals(previous)) index.replaceSlots(scope,keep);
        }
        for (String scope:scopes) if (!original.path(scope).equals(finalSlots.get(scope)))
            index.replaceSlots(scope,(ObjectNode)finalSlots.get(scope));
    }
    private BoxPlantRequest plant(Index index,String key,JsonNode value) {
        if (!value.isNull() && (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue()<=0)) throw invalid();
        return new BoxPlantRequest(index.members.local(key),value.isNull()?null:value.intValue());
    }
    private static boolean samePhysical(JsonNode a,JsonNode b) {
        return List.of("source_type","native_sensor_id","native_pump_id","zigbee_coordinator_id","zigbee_ieee_address")
                .stream().allMatch(k->a.path(k).equals(b.path(k)));
    }
}
