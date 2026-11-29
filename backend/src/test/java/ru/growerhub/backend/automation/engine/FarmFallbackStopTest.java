package ru.growerhub.backend.automation.engine;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import ru.growerhub.backend.automation.jpa.FarmExecutionTargetEntity;
import ru.growerhub.backend.automation.jpa.FarmExecutionTargetRepository;
import ru.growerhub.backend.automation.contract.FarmExecutionData.NodeWork;
import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.automation.jpa.FarmExecutionRepository;
import ru.growerhub.backend.common.config.LocalFarmSettings;
import ru.growerhub.backend.common.contract.DomainException;

class FarmFallbackStopTest {
    @Test
    void commissionedBoardKeepsItsLocalRouteUntilCloudAndHardwareConfirm(@TempDir Path temp) {
        String board="GROVIKA_123ABC", topic="gh/dev/"+board;
        var farms=mock(FarmExecutionRepository.class);
        var targets=mock(FarmExecutionTargetRepository.class);
        Map<String,FarmExecutionTargetEntity> rows=new HashMap<>();
        when(targets.findById(anyString())).thenAnswer(c->Optional.ofNullable(rows.get(c.getArgument(0))));
        when(targets.save(any())).thenAnswer(c->{FarmExecutionTargetEntity row=c.getArgument(0);rows.put(row.topicBase,row);return row;});
        when(targets.findByFarmId(7)).thenAnswer(c->List.copyOf(rows.values()));
        var service=new FarmExecutionService(farms,targets,null,null,null,new LocalFarmSettings(true,false),Clock.systemUTC(),temp.resolve("barrier"));
        var farm=new FarmExecutionEntity();farm.farmId=7;farm.authority="local";farm.mode="autonomous";
        farm.generation=UUID.randomUUID();farm.nodeToken="paired";farm.revision=4;
        when(farms.lock(7)).thenReturn(Optional.of(farm));
        assertThrows(DomainException.class,()->service.updateLocalRoutes(7,Set.of(topic),key->false));
        service.updateLocalRoutes(7,Set.of(topic),board::equals);
        assertThat(service.localOnlyBoards(7)).containsExactly(board);
        assertThrows(DomainException.class,()->service.updateLocalRoutes(7,Set.of("gh/z2m/another"),key->true));
        var node=new NodeWork(7,farm.generation,"paired","local","reliability",5,null,false,null);
        service.confirmRegisteredBoard(node,board);
        assertThat(rows.get(topic).localOnly).isTrue();
        farm.mode="reliability";farm.revision=5;
        service.confirmRegisteredBoard(node,board);
        assertThat(rows.get(topic).localOnly).isFalse();
        assertThrows(DomainException.class,()->service.updateLocalRoutes(7,Set.of("gh/dev/GROVIKA_AAAAAA"),key->true));
        assertThat(service.registerCloudBoards(8,Set.of(board))).isEmpty();
    }

    @Test
    void onlyAStopFromAFreshFallbackRoutePassesTheCloudFence(@TempDir Path temp) {
        String topic="gh/dev/GROVIKA_TEST/cmd";
        var farms=mock(FarmExecutionRepository.class);
        var farm=new FarmExecutionEntity();
        farm.authority="local";
        farm.mode="reliability";
        when(farms.lockTarget(topic)).thenReturn(Optional.of(farm));
        var service=new FarmExecutionService(farms,null,null,null,null,new LocalFarmSettings(false,false),Clock.systemUTC(),temp.resolve("barrier"));
        var publish=mock(Runnable.class);
        assertThrows(DomainException.class,()->service.publish(topic,publish));
        assertThrows(DomainException.class,()->service.publish(topic,()->false,publish));
        service.publish(topic,()->true,publish);
        farm.mode="autonomous";
        assertThrows(DomainException.class,()->service.publish(topic,()->true,publish));
        verify(publish,times(1)).run();
    }
}
