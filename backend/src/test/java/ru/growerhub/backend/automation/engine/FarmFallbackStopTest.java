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
import ru.growerhub.backend.automation.contract.FarmExecutionData.HandoffRequest;
import ru.growerhub.backend.automation.jpa.FarmExecutionChangeEntity;
import ru.growerhub.backend.automation.jpa.FarmExecutionChangeRepository;
import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.automation.jpa.FarmExecutionRepository;
import ru.growerhub.backend.common.config.LocalFarmSettings;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.pump.contract.WateringExchange;
import ru.growerhub.backend.automation.jpa.AutomationBoxEntity;

class FarmFallbackStopTest {
    @Test
    void homeWateringIsOnlyVisibleForItsZoneAndExpiresOnLostContactOrExecutorChange(@TempDir Path temp) {
        var farms=mock(FarmExecutionRepository.class);
        var clock=mock(Clock.class);
        var now=java.time.Instant.parse("2026-01-03T08:30:00Z");
        when(clock.instant()).thenReturn(now);
        var f=new FarmExecutionEntity();
        f.farmId=7; f.generation=UUID.randomUUID(); f.mode="reliability"; f.authority="local"; f.revision=3;
        when(farms.findById(7)).thenReturn(Optional.of(f));
        var service=new FarmExecutionService(farms,null,null,null,null,new LocalFarmSettings(false,false),clock,temp.resolve("barrier"));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"exchangePeriod",java.time.Duration.ofSeconds(10));
        var box=mock(AutomationBoxEntity.class);
        var zone=UUID.randomUUID();
        when(box.getRoomId()).thenReturn(7);
        when(box.getFarmLinkId()).thenReturn(UUID.randomUUID());
        var live=new WateringExchange.Live(zone,"running",java.time.LocalDateTime.ofInstant(now,java.time.ZoneOffset.UTC),8);
        var report=new WateringExchange.Page(f.generation,3,0,List.of(),List.of(live),List.of());
        service.rememberWatering(f,report);
        assertThat(service.liveWatering(box)).isNull();
        when(box.getFarmLinkId()).thenReturn(zone);
        assertThat(service.liveWatering(box)).isEqualTo(live);
        when(clock.instant()).thenReturn(now.plusSeconds(20));
        assertThat(service.liveWatering(box)).isNull();
        service.rememberWatering(f,report);
        f.standbyEpoch++;
        assertThat(service.liveWatering(box)).isNull();
        f.standbyPhase="cloud";
        assertThrows(DomainException.class,()->service.wateringScope(f,3));
        assertThrows(DomainException.class,()->service.settingsCloud(7,"x".repeat(43),f.generation));
    }

    @Test
    void reserveNeedsWitnessAndRejectsLateGrantsAndOfflineStarts(@TempDir Path temp) throws Exception {
        var farms=mock(FarmExecutionRepository.class);
        var clock=mock(Clock.class);
        var now=java.time.Instant.parse("2026-01-03T08:30:00Z");
        when(clock.instant()).thenReturn(now);
        var farm=new FarmExecutionEntity();
        farm.farmId=7; farm.generation=UUID.randomUUID(); farm.mode="reliability"; farm.authority="local"; farm.revision=3;
        var link="r".repeat(43);
        farm.linkHash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(link.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        when(farms.lock(7)).thenReturn(Optional.of(farm));
        when(farms.lockTarget("gh/dev/board")).thenReturn(Optional.of(farm));
        when(farms.standbyRuntime(7)).thenReturn("{}");
        var service=new FarmExecutionService(farms,null,null,null,null,new LocalFarmSettings(false,false),clock,temp.resolve("barrier"));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"standbyLease",java.time.Duration.ofSeconds(30));
        var send=mock(Runnable.class);
        assertThrows(DomainException.class,()->service.publish("gh/dev/board",send));
        var take=new ru.growerhub.backend.automation.contract.FarmExecutionData.StandbyRequest(farm.generation,3,5,"assume",null);
        assertThrows(DomainException.class,()->service.standby(7,"x".repeat(43),take));
        service.standby(7,link,take);
        service.publish("gh/dev/board",send);
        assertThrows(DomainException.class,()->service.waterBoundary("gh/dev/board"));
        when(clock.instant()).thenReturn(now.plusSeconds(30));
        assertThrows(DomainException.class,()->service.publish("gh/dev/board",send));
        assertThrows(DomainException.class,()->service.standby(7,link,take));
        var close=new ru.growerhub.backend.automation.contract.FarmExecutionData.StandbyRequest(farm.generation,3,5,"close",null);
        service.standby(7,link,close);
        assertThrows(DomainException.class,()->service.standby(7,link,take));
        var book=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("v",1);
        when(farms.acceptRuntime(7,book.toString())).thenReturn(true);
        var next=new ru.growerhub.backend.automation.contract.FarmExecutionData.StandbyRequest(farm.generation,3,6,"assume",book);
        service.standby(7,link,next);
        assertThat(service.waterBoundary("gh/dev/board").route()).isEqualTo("cloud");
        farm.mode="autonomous";
        assertThrows(DomainException.class,()->service.standby(7,link,next));
        assertThrows(DomainException.class,()->service.publish("gh/dev/board",send));
        verify(send,times(1)).run();
    }

    @Test
    void plannedCloudModeParksAndRestoresTheSameLink(@TempDir Path temp) throws Exception {
        var farms=mock(FarmExecutionRepository.class);
        var changes=mock(FarmExecutionChangeRepository.class);
        var now=java.time.Instant.parse("2026-01-03T08:30:00Z");
        var service=new FarmExecutionService(farms,null,changes,null,null,new LocalFarmSettings(false,false),
                Clock.fixed(now,java.time.ZoneOffset.UTC),temp.resolve("barrier"));
        var f=new FarmExecutionEntity();
        f.farmId=7; f.generation=UUID.randomUUID(); f.mode="reliability"; f.authority="local"; f.revision=12;
        f.standbyPhase="local"; f.homeSwitchCapable=true;
        var link="r".repeat(43);
        f.linkHash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(link.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        var generation=f.generation;
        when(farms.lock(7)).thenReturn(Optional.of(f));
        when(farms.lockTarget("gh/dev/BOARD/cmd")).thenReturn(Optional.of(f));
        var send=mock(Runnable.class);
        for (String mode : List.of("cloud","reliability","cloud")) {
            long rev=f.revision;
            boolean keep=rev<14;
            var change=new FarmExecutionChangeEntity();
            change.id=UUID.randomUUID(); change.farmId=7; change.generation=generation;
            change.mode=mode; change.keepLink=keep; change.status="pending"; change.baseRevision=rev; change.applyAfter=now;
            when(changes.findById(change.id)).thenReturn(Optional.of(change));
            var request=new HandoffRequest(generation,change.id,rev,"claim",null);
            assertThat(service.handoffChange(service.handoffAccess(7,link,request),request)).isSameAs(change);
            service.claimHandoff(f,change);
            service.claimHandoff(f,change);
            assertThrows(DomainException.class,()->service.publish("gh/dev/BOARD/cmd",send));
            var complete=service.completeHandoff(f,change);
            assertThat(complete.revision()).isEqualTo(rev+1);
            assertThat(complete.mode()).isEqualTo(mode);
            assertThat(complete.generation()).isEqualTo(generation);
            if ("cloud".equals(mode)) service.publish("gh/dev/BOARD/cmd",send);
            else assertThrows(DomainException.class,()->service.publish("gh/dev/BOARD/cmd",send));
            if (keep) assertThat(f.generation).isEqualTo(generation);
            else {
                assertThat(f.generation).isNotEqualTo(generation);
                assertThat(f.linkHash).isNull();
                assertThrows(DomainException.class,()->service.handoffAccess(7,link,request));
            }
        }
        verify(send,times(2)).run();
    }

    @Test
    void onlyTheCurrentHandoffCanSendAPolicyWhileOrdinaryCommandsAreFenced(@TempDir Path temp) throws Exception {
        var farms=mock(FarmExecutionRepository.class);
        var f=new FarmExecutionEntity();
        f.farmId=7; f.generation=UUID.randomUUID(); f.handoffId=UUID.randomUUID(); f.revision=12;
        f.authority="local"; f.mode="reliability"; f.nodeToken="linked"; f.handoffRoute="cloud";
        java.nio.file.Files.writeString(temp.resolve("standby-7.json"),
                "{\"generation\":\""+f.generation+"\",\"owner\":\"cloud\"}");
        String topic="gh/dev/GROVIKA_123ABC/cmd";
        String request=f.handoffId.toString().replace("-","");
        when(farms.lockTarget(topic)).thenReturn(Optional.of(f));
        var home=new FarmExecutionService(farms,null,null,null,null,new LocalFarmSettings(true,false),
                Clock.systemUTC(),temp.resolve("paused"));
        var cloud=new FarmExecutionService(farms,null,null,null,null,new LocalFarmSettings(false,false),
                Clock.systemUTC(),temp.resolve("paused"));
        var send=mock(Runnable.class);
        assertThrows(DomainException.class,()->home.publish(topic,send));
        assertThrows(DomainException.class,()->home.publishHandoffPolicy(topic,"cloud",14,request,send));
        assertThrows(DomainException.class,()->home.publishHandoffPolicy(topic,"cloud",13,"old",send));
        assertThrows(DomainException.class,()->cloud.publishHandoffPolicy(topic,"cloud",13,request,send));
        home.publishHandoffPolicy(topic,"cloud",13,request,send);
        f.authority="cloud"; f.mode="cloud"; f.standbyPhase="parked"; f.handoffRoute=null;
        assertThrows(DomainException.class,()->cloud.publish(topic,send));
        assertThrows(DomainException.class,()->home.publishHandoffPolicy(topic,"reliability",13,request,send));
        cloud.publishHandoffPolicy(topic,"reliability",13,request,send);
        f.handoffId=null;
        assertThrows(DomainException.class,()->cloud.publishHandoffPolicy(topic,"reliability",13,request,send));
        verify(send,times(2)).run();
    }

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
