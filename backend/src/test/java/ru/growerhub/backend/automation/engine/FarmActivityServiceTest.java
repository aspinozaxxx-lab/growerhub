package ru.growerhub.backend.automation.engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import ru.growerhub.backend.automation.contract.AutomationData.*;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.automation.contract.RuleData;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.automation.jpa.FarmExecutionRepository;
import ru.growerhub.backend.common.config.automation.RuleSettings;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.common.contract.DomainException;

class FarmActivityServiceTest {
    @Test
    void showsHomeStatusWithoutChangingExecutionAndRefreshesHistoryAfterRestart() throws Exception {
        var db=mock(FarmExecutionRepository.class);
        var rules=mock(RuleService.class);
        var limits=mock(RuleSettings.class);
        when(limits.maximum()).thenReturn(50);
        when(limits.historyLimit()).thenReturn(50);
        var json=new ObjectMapper().findAndRegisterModules();
        var clock=mock(Clock.class);
        var now=Instant.parse("2026-12-27T09:00:00Z");
        when(clock.instant()).thenReturn(now);
        var service=new FarmActivityService(db,rules,limits,json,clock,Duration.ofSeconds(10));
        var f=new FarmExecutionEntity();
        f.farmId=7; f.generation=UUID.randomUUID(); f.mode="reliability"; f.authority="local"; f.revision=5;
        when(db.findById(7)).thenReturn(Optional.of(f));
        var owner=new AuthenticatedUser(1,"user");
        var id=UUID.randomUUID();
        var zone=UUID.randomUUID();
        var definition=new RuleData.Definition(1,"test","ROOM",7,null,null,List.of(),10);
        var rule=new RuleData.Rule(id,1,true,definition,"test",null,"done");
        var time=LocalDateTime.ofInstant(now,ZoneOffset.UTC);
        var run=new RuleData.Run(UUID.randomUUID(),1,"completed",2,"done",json.createObjectNode().put("ok",true),time,null);
        when(rules.list(owner)).thenReturn(List.of(rule));
        when(rules.history(id,owner)).thenReturn(List.of(run));
        var state=new ScenarioState(18,"BOX",99,"BOX_CLIMATE","stale","offline",time,null,false,null,null,null,Map.of(),time);
        var home=farm(99,List.of(state));
        var cloud=farm(2,List.of());
        var original=new FarmsOverview(List.of(cloud),null,List.of(),null);
        var data=service.snapshot(f,Map.of(99,zone),owner,home,null);
        var wire=json.readValue(json.writeValueAsBytes(data),Activity.class);
        var ack=service.accept(f,Map.of(2,zone),owner,wire);
        var states=service.display(original,1).farms().getFirst().greenhouses().getFirst().states();
        assertEquals(2,states.getFirst().scopeId());
        assertEquals("stale",states.getFirst().status());
        assertTrue(cloud.greenhouses().getFirst().states().isEmpty());
        assertNull(service.trace(2,rule));
        assertEquals(original,service.display(original,2));
        var next=service.snapshot(f,Map.of(99,zone),owner,home,ack);
        assertNull(next.rules().get(id).events());
        service.accept(f,Map.of(2,zone),owner,next);
        assertEquals(List.of(run),service.trace(1,rule).events());
        var restarted=new FarmActivityService(db,rules,limits,json,clock,Duration.ofSeconds(10));
        var missing=restarted.accept(f,Map.of(2,zone),owner,next);
        assertTrue(missing.tags().isEmpty());
        assertEquals(List.of(run),service.snapshot(f,Map.of(99,zone),owner,home,missing).rules().get(id).events());
        when(clock.instant()).thenReturn(now.plusSeconds(21));
        assertEquals(original,service.display(original,1));
        assertNull(service.trace(1,rule));
        f.standbyEpoch++;
        assertThrows(DomainException.class,()->service.accept(f,Map.of(2,zone),owner,wire));
        verify(db,never()).save(any());
    }

    private UserFarm farm(int id,List<ScenarioState> states) {
        var b=new Greenhouse(id,7,"test",true,List.of(),List.of(),List.of(),states,Map.of(),List.of(),null,null);
        return new UserFarm(7,"farm",true,null,List.of(),List.of(),List.of(),List.of(b),List.of(),null,null);
    }
}
