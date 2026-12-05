package ru.growerhub.backend.automation.engine;

import static org.assertj.core.api.Assertions.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.common.contract.DomainException;

class FarmManualCommandsTest {
    @Test void onlyTheCurrentExecutorCanTakeAnUnexpiredRequestOnceAndAcknowledgeIt() {
        var clock=Clock.fixed(Instant.parse("2026-12-05T00:00:00Z"),ZoneOffset.UTC);
        var commands=new FarmManualCommands(clock,Duration.ofSeconds(10),4);
        var farm=new FarmExecutionEntity();
        farm.farmId=7; farm.generation=UUID.randomUUID(); farm.mode="reliability"; farm.authority="local"; farm.revision=3;
        var ch=new Channel(UUID.randomUUID(),"0x01","state",null,null,null);
        var request=new DeviceCommand(UUID.randomUUID(),ch,"ON",null,null,null);
        assertThatThrownBy(()->commands.submit(farm,request)).isInstanceOf(DomainException.class);
        assertThat(commands.poll(farm,Map.of())).isEmpty();
        var result=commands.submit(farm,request);
        assertThat(commands.submit(farm,request)).isSameAs(result);
        assertThat(commands.poll(farm,Map.of())).extracting(d->d.command().id()).containsExactly(request.id());
        assertThat(commands.poll(farm,Map.of())).isEmpty();
        farm.revision++;
        commands.complete(farm,new DeviceAnswer(request.id(),null,null));
        assertThat(result).isNotDone();
        farm.revision--;
        commands.complete(farm,new DeviceAnswer(request.id(),null,null));
        assertThat(result.join().id()).isEqualTo(request.id());
        farm.mode="autonomous";
        assertThatThrownBy(()->commands.submit(farm,request)).isInstanceOf(DomainException.class);
    }
}
