package ru.growerhub.backend.pump;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import ru.growerhub.backend.IntegrationTestBase;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.device.jpa.DeviceEntity;
import ru.growerhub.backend.device.jpa.DeviceRepository;
import ru.growerhub.backend.device.engine.DeviceShadowStore;
import ru.growerhub.backend.journal.jpa.PlantJournalWateringDetailsEntity;
import ru.growerhub.backend.journal.jpa.PlantJournalWateringDetailsRepository;
import ru.growerhub.backend.plant.jpa.PlantEntity;
import ru.growerhub.backend.plant.jpa.PlantMetricSampleRepository;
import ru.growerhub.backend.plant.jpa.PlantRepository;
import ru.growerhub.backend.pump.contract.PumpAck;
import ru.growerhub.backend.pump.contract.PumpCommandGateway;
import ru.growerhub.backend.pump.contract.PumpSessionData;
import ru.growerhub.backend.pump.contract.WateringExchange.*;
import ru.growerhub.backend.pump.engine.PumpService;
import ru.growerhub.backend.pump.jpa.PumpEntity;
import ru.growerhub.backend.pump.jpa.PumpRepository;
import ru.growerhub.backend.user.jpa.UserEntity;
import ru.growerhub.backend.user.jpa.UserRepository;

@SpringBootTest(properties = {
        "automation.workerPeriodMs=3600000",
        "automation.wateringWorkerPeriodMs=3600000"
})
class PumpSessionIntegrationTest extends IntegrationTestBase {
    private static final int BOX_ID = 701;

    @Autowired
    private PumpFacade pumpFacade;

    @Autowired
    private PumpService pumpService;

    @Autowired
    private PumpRepository pumpRepository;

    @Autowired
    private DeviceRepository deviceRepository;

    @Autowired
    private PlantRepository plantRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlantJournalWateringDetailsRepository wateringDetailsRepository;

    @Autowired
    private PlantMetricSampleRepository metricRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @MockBean
    private PumpCommandGateway commandGateway;

    @SpyBean
    private DeviceShadowStore shadowStore;
    @SpyBean
    private ru.growerhub.backend.automation.AutomationFacade automation;

    @BeforeEach
    void setUp() {
        reset(commandGateway);
        when(commandGateway.getAck(any())).thenReturn(null);
        clearDatabase();
    }

    @Test
    void historyRestoresTransferredBoxAndPlantWithoutOperatingPumpOrDuplicatingTheJournal() {
        var f=fixture("history",true);
        var scope=historyScope(f);
        var cycle=cycle(f,scope);
        var message=new Page(scope.generation(),3,1,List.of(cycle),List.of(),List.of());
        assertEquals(List.of(75L),pumpFacade.receiveWateringPage(scope,message).sessions());
        long id=jdbcTemplate.queryForObject("select id from pump_watering_sessions",Long.class);
        assertEquals("watering:701:schedule:2026-10-12:16:00",
                jdbcTemplate.queryForObject("select execution_key from pump_watering_sessions",String.class));
        jdbcTemplate.update("delete from plant_journal_watering_details");
        jdbcTemplate.update("delete from plant_journal_entries");
        jdbcTemplate.update("delete from pump_watering_session_plants");
        jdbcTemplate.update("delete from pump_watering_session_boxes");
        jdbcTemplate.update("update pump_watering_sessions set journal_eligible=false, completion_reason='executor_transfer',history_generation=null");
        assertEquals(0,pumpFacade.boxStatistics(BOX_ID,"month",20,null).sessionCount());
        assertEquals(List.of(75L),pumpFacade.receiveWateringPage(scope,message).sessions());
        assertEquals(List.of(75L),pumpFacade.receiveWateringPage(scope,message).sessions());
        var result=pumpFacade.boxStatistics(BOX_ID,"month",20,null);
        assertEquals(1,result.sessionCount());
        assertEquals(60,result.activeDurationS());
        assertEquals(0.1,result.knownVolumeL(),0.0001);
        assertEquals(id,result.sessions().getFirst().id());
        assertEquals("duration",result.sessions().getFirst().completionReason());
        assertEquals(f.plant().getId(),result.sessions().getFirst().boxes().getFirst().plants().getFirst().plantId());
        assertNull(result.activeSession());
        assertEquals(1,wateringDetailsRepository.count());
        assertEquals(0,metricRepository.count());
        assertTrue(pumpFacade.wateringPage(scope,3,1,true,Receipt.EMPTY).cycles().isEmpty());
        var next=historyScope(f);
        var page=pumpFacade.wateringPage(next,3,1,true,Receipt.EMPTY);
        assertEquals(1,page.cycles().size());
        assertEquals(id,page.cycles().getFirst().id());
        assertEquals(page,pumpFacade.wateringPage(next,3,1,true,Receipt.EMPTY));
        pumpFacade.receiveWateringPage(next,new Page(next.generation(),3,1,List.of(),List.of(),List.of(id)));
        assertTrue(pumpFacade.wateringPage(next,3,1,true,Receipt.EMPTY).cycles().isEmpty());
        org.mockito.Mockito.verifyNoInteractions(commandGateway);
    }

    @Test
    void directPumpReadingsBelongToTheBoundPlantAndDoNotInflateGreenhouseTotals() {
        var f=fixture("direct",true);
        var base=historyScope(f);
        var plant=f.plant().getId();
        var key=plantRepository.findById(plant).orElseThrow().getFarmLinkId();
        var scope=new Scope(base.farmId(),base.ownerId(),base.generation(),base.routes(),base.zones(),java.util.Set.of(plant));
        var sample=new Direct(78,key,LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1).withNano(0),3,0.002,null,null);
        var page=new Page(base.generation(),3,1,List.of(),List.of(),List.of(),List.of(sample),List.of());
        assertTrue(pumpFacade.receiveWateringPage(scope,page).empty());
        jdbcTemplate.update("insert into pump_plant_bindings(pump_id,plant_id,rate_ml_per_hour) values(?,?,?)",
                f.pump().getId(),plant,2000);
        assertTrue(pumpFacade.receiveWateringPage(base,page).empty());
        assertEquals(List.of(78),pumpFacade.receiveWateringPage(scope,page).direct());
        assertEquals(List.of(78),pumpFacade.receiveWateringPage(scope,page).direct());
        assertEquals(1,wateringDetailsRepository.count());
        assertEquals(1,metricRepository.count());
        assertEquals(0,pumpFacade.boxStatistics(BOX_ID,"month",20,null).sessionCount());
        assertTrue(pumpFacade.wateringPage(scope,3,1,true,Receipt.EMPTY).direct().isEmpty());
        jdbcTemplate.update("update plant_journal_watering_details set history_generation=null");
        var reply=pumpFacade.wateringPage(scope,3,1,true,Receipt.EMPTY);
        assertEquals(1,reply.direct().size());
        pumpFacade.receiveWateringPage(scope,new Page(base.generation(),3,1,List.of(),List.of(),List.of(),List.of(),
                List.of(reply.direct().getFirst().id())));
        assertTrue(pumpFacade.wateringPage(scope,3,1,true,Receipt.EMPTY).direct().isEmpty());
        org.mockito.Mockito.verifyNoInteractions(commandGateway);
    }

    @Test
    void legacyPumpHistoryWithoutExecutorKeyIsMatchedAndMissingDiaryIsRebuiltOnlyOnce() {
        var f=fixture("legacy",true);
        var scope=historyScope(f);
        var page=new Page(scope.generation(),3,1,List.of(cycle(f,scope)),List.of(),List.of());
        pumpFacade.receiveWateringPage(scope,page);
        jdbcTemplate.update("update pump_watering_sessions set user_id=null, executor_key=null, history_generation=null");
        long id=jdbcTemplate.queryForObject("select id from pump_watering_sessions",Long.class);
        jdbcTemplate.update("delete from plant_journal_watering_details");
        jdbcTemplate.update("delete from plant_journal_entries");
        assertEquals(1,pumpFacade.wateringPage(scope,3,1,false,Receipt.EMPTY).cycles().size());
        var ack=new Page(scope.generation(),3,1,List.of(),List.of(),List.of(id));
        pumpFacade.receiveWateringPage(scope,ack);
        assertEquals(1,wateringDetailsRepository.count());
        assertEquals(List.of(75L),pumpFacade.receiveWateringPage(scope,page).sessions());
        assertEquals(1,wateringDetailsRepository.count());
        assertEquals(1,pumpFacade.boxStatistics(BOX_ID,"month",20,null).sessionCount());
        assertTrue(pumpFacade.wateringPage(scope,3,1,false,Receipt.EMPTY).cycles().isEmpty());
        jdbcTemplate.update("update pump_watering_session_plants set owner_id=null");
        assertTrue(pumpFacade.wateringPage(historyScope(f),3,1,false,Receipt.EMPTY).cycles().isEmpty());
        org.mockito.Mockito.verifyNoInteractions(commandGateway);
    }

    @Test
    void historyRejectsOtherOwnerGenerationRouteAndUnknownZoneAndNeverClosesRunningSession() {
        var f=fixture("route",true);
        var scope=historyScope(f);
        var cycle=cycle(f,scope);
        var page=new Page(scope.generation(),1,1,List.of(cycle),List.of(),List.of());
        var badRoute=new Scope(91,scope.ownerId(),scope.generation(),java.util.Set.of("gh/dev/not-owned"),scope.zones());
        assertThrows(DomainException.class,()->pumpFacade.receiveWateringPage(badRoute,page));
        assertThrows(DomainException.class,()->pumpFacade.receiveWateringPage(historyScope(f),page));
        var badZone=new Scope(91,scope.ownerId(),scope.generation(),scope.routes(),java.util.Map.of());
        assertTrue(pumpFacade.receiveWateringPage(badZone,page).empty());
        var other=fixture("other",true);
        var badOwner=new Scope(91,other.user().id(),scope.generation(),scope.routes(),scope.zones());
        assertTrue(pumpFacade.receiveWateringPage(badOwner,page).empty());
        assertEquals(0,jdbcTemplate.queryForObject("select count(*) from pump_watering_sessions",Integer.class));
        var active=start(f,PumpSessionData.MODE_TIMED,120,null,false,null,null,60,List.of());
        var report=pumpFacade.wateringPage(scope,1,1,true,Receipt.EMPTY);
        assertTrue(report.cycles().isEmpty());
        assertEquals(1,report.live().size());
        assertTrue(pumpFacade.wateringPage(scope,1,1,false,Receipt.EMPTY).live().isEmpty());
        jdbcTemplate.update("update pump_watering_sessions set started_at=? where id=?",cycle.start(),active.id());
        assertTrue(pumpFacade.receiveWateringPage(scope,page).empty());
        assertEquals(1,jdbcTemplate.queryForObject("select count(*) from pump_watering_sessions where active_device_key is not null",Integer.class));
        assertEquals(0,wateringDetailsRepository.count());
    }

    private Scope historyScope(Fixture f) {
        return new Scope(91,f.user().id(),java.util.UUID.randomUUID(),java.util.Set.of("gh/dev/"+f.device().getDeviceId()),
                java.util.Map.of(BOX_ID,java.util.UUID.randomUUID()));
    }

    private Cycle cycle(Fixture f,Scope scope) {
        var key=plantRepository.findById(f.plant().getId()).orElseThrow().getFarmLinkId();
        var zone=scope.zones().get(BOX_ID);
        var end=LocalDateTime.now(ZoneOffset.UTC).withNano(0);
        return new Cycle(75L,"gh/dev/"+f.device().getDeviceId(),0,null,null,"pump","automation","timed","completed",
                "duration",60,60,null,false,null,null,end.minusMinutes(1),end,null,null,null,null,true,
                "watering:"+zone+":schedule:2026-10-12:16:00",List.of(new Zone(zone,"Box","Farm",List.of(new Plant(key,"Plant",6000,60,0.1)))));
    }

    @Test
    void inheritedWaterWaitsForDirectOffThenAllowsANewCycle() {
        var f=fixture("standby",true);
        var first=start(f,PumpSessionData.MODE_TIMED,12,null,false,null,null,60,List.of());
        var now=LocalDateTime.now(ZoneOffset.UTC);
        var since=now.minusSeconds(6).toInstant(ZoneOffset.UTC);
        var route="gh/dev/"+f.device().getDeviceId();
        var boundary=new ru.growerhub.backend.automation.contract.FarmExecutionData.WaterBoundary(since,"cloud",9);
        org.mockito.Mockito.doReturn(boundary).when(automation).waterBoundary(route);
        jdbcTemplate.update("update pump_watering_sessions set phase='handover',phase_started_at=?,handover_pending_s=12 where id=?",now.minusSeconds(12),first.id());
        reset(commandGateway);
        jdbcTemplate.update("merge into device_state_last(device_id,state_json,updated_at,direct_pump_at,direct_pump_status,direct_broker_route,direct_policy_revision) key(device_id) values(?,?,?,?,?,?,?)",
                f.device().getDeviceId(),"{}",now,now.minusSeconds(7),"off","cloud",9);
        assertEquals("handover",advance(first,1,true,false,List.of()).phase());
        jdbcTemplate.update("update device_state_last set direct_pump_at=?,direct_pump_status='on' where device_id=?",now,f.device().getDeviceId());
        assertEquals("handover",advance(first,1,true,true,List.of()).phase());
        assertThrows(DomainException.class,()->start(f,PumpSessionData.MODE_TIMED,5,null,false,null,null,60,List.of()));
        jdbcTemplate.update("update device_state_last set direct_pump_status='off',direct_broker_route='local' where device_id=?",f.device().getDeviceId());
        assertEquals("handover",advance(first,1,true,false,List.of()).phase());
        jdbcTemplate.update("update device_state_last set direct_broker_route='cloud' where device_id=?",f.device().getDeviceId());
        var done=pumpFacade.advanceSession(first.id(),new PumpSessionData.LeakProbe(true,false,List.of()),now.plusSeconds(1));
        assertEquals(PumpSessionData.PHASE_COMPLETED,done.phase());
        assertEquals(12,done.activeDurationS());
        verify(commandGateway,org.mockito.Mockito.never()).publishStart(any(),any(),any(),any());
        var next=start(f,PumpSessionData.MODE_TIMED,5,null,false,null,null,60,List.of());
        assertEquals(PumpSessionData.PHASE_RUNNING,next.phase());
        verify(commandGateway,times(1)).publishStart(any(),any(),any(),any());
    }

    @Test
    void pulseCountsOnlyRunTimeAndWritesSessionJournalAndStatistics() {
        Fixture fixture = fixture("pulse", true);
        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                2,
                null,
                true,
                1,
                1,
                3600,
                List.of()
        );

        PumpSessionData.View pulseStopping = advance(started, 2, true, true, List.of());
        assertEquals(PumpSessionData.PHASE_STOPPING, pulseStopping.phase());
        PumpSessionData.View pause = advance(pulseStopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_PAUSE, pause.phase());
        assertEquals(1, pause.activeDurationS());

        PumpSessionData.View secondRun = advance(pause, 2, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_RUNNING, secondRun.phase());

        PumpSessionData.View stopping = advance(secondRun, 2, true, true, List.of());
        assertEquals(PumpSessionData.PHASE_STOPPING, stopping.phase());
        assertEquals(PumpSessionData.REASON_DURATION, stopping.completionReason());
        assertEquals(2, stopping.activeDurationS());

        PumpSessionData.View completed = advance(stopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_COMPLETED, completed.phase());
        assertNull(pumpFacade.currentSession(fixture.pump().getId()));

        List<PlantJournalWateringDetailsEntity> details = wateringDetailsRepository.findAll();
        assertEquals(1, details.size());
        assertEquals(completed.id(), details.get(0).getPumpSessionId());
        assertEquals(2, details.get(0).getDurationS());
        assertEquals(0.002, details.get(0).getWaterVolumeL());
        assertEquals(PumpSessionData.MODE_TIMED, details.get(0).getMode());
        assertEquals(PumpSessionData.REASON_DURATION, details.get(0).getCompletionReason());
        assertEquals(1, metricRepository.count());

        PumpSessionData.BoxStatistics statistics = pumpFacade.boxStatistics(BOX_ID, "day", 20, null);
        assertEquals(1, statistics.sessionCount());
        assertEquals(2, statistics.activeDurationS());
        assertEquals(0.002, statistics.knownVolumeL());
        assertFalse(statistics.partialVolume());
        assertEquals(1L, statistics.modeCounts().get(PumpSessionData.MODE_TIMED));
        assertEquals(1L, statistics.reasonCounts().get(PumpSessionData.REASON_DURATION));

        PumpSessionData.View repeated = advance(completed, 30, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_COMPLETED, repeated.phase());
        assertEquals(1, wateringDetailsRepository.count());
    }

    @Test
    void leakStopsTimedRunAndUntilLeakPause() {
        Fixture timedFixture = fixture("timed-leak", true);
        PumpSessionData.LeakTarget leak = leak(false);
        PumpSessionData.View timed = start(
                timedFixture,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                3600,
                List.of(leak)
        );
        PumpSessionData.View timedStopping = advance(timed, 2, true, true, List.of(leakState(true)));
        assertEquals(PumpSessionData.PHASE_STOPPING, timedStopping.phase());
        assertEquals(PumpSessionData.REASON_LEAK, timedStopping.completionReason());
        PumpSessionData.View timedDone = advance(timedStopping, 1, true, false, List.of(leakState(true)));
        assertEquals(PumpSessionData.PHASE_COMPLETED, timedDone.phase());

        Fixture pauseFixture = fixture("pause-leak", true);
        PumpSessionData.View untilLeak = start(
                pauseFixture,
                PumpSessionData.MODE_UNTIL_LEAK,
                null,
                10,
                true,
                1,
                10,
                3600,
                List.of(leak(false))
        );
        PumpSessionData.View pulseStopping = advance(untilLeak, 2, true, true, List.of(leakState(false)));
        PumpSessionData.View pause = advance(pulseStopping, 1, true, false, List.of(leakState(false)));
        assertEquals(PumpSessionData.PHASE_PAUSE, pause.phase());
        PumpSessionData.View pauseDone = advance(pause, 1, true, false, List.of(leakState(true)));
        assertEquals(PumpSessionData.PHASE_COMPLETED, pauseDone.phase());
        assertEquals(1, pauseDone.activeDurationS());
        assertEquals(PumpSessionData.REASON_LEAK, pauseDone.completionReason());
        assertEquals(2, wateringDetailsRepository.count());
    }

    @Test
    void ambiguousInitialStartErrorKeepsSlotUntilConfirmedOffAndNeverJournals() {
        Fixture publishFailure = fixture("publish-error", true);
        doThrow(new DomainException("unavailable", "publisher unavailable"))
                .when(commandGateway)
                .publishStart(any(), any(), any(), any());

        assertThrows(DomainException.class, () -> start(
                publishFailure,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                3600,
                List.of()
        ));
        verify(commandGateway, times(1)).publishStop(any(), any(), any());
        PumpSessionData.View stopping = pumpFacade.currentSession(publishFailure.pump().getId());
        assertEquals(PumpSessionData.PHASE_STOPPING, stopping.phase());
        assertEquals(PumpSessionData.REASON_COMMAND_ERROR, stopping.completionReason());
        assertThrows(DomainException.class, () -> start(
                publishFailure,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                3600,
                List.of()
        ));
        PumpSessionData.View failed = advance(stopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_FAILED, failed.phase());
        assertEquals(PumpSessionData.REASON_COMMAND_ERROR, failed.completionReason());
        assertEquals(0, wateringDetailsRepository.count());

        reset(commandGateway);
        when(commandGateway.getAck(any())).thenReturn(null);
        Fixture negativeAck = fixture("negative-ack", true);
        PumpSessionData.View started = start(
                negativeAck,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                3600,
                List.of()
        );
        when(commandGateway.getAck(started.correlationId()))
                .thenReturn(new PumpAck(started.correlationId(), "declined", "relay error", "idle", negativeAck.device().getDeviceId()));
        PumpSessionData.View rejected = advance(started, 0, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_FAILED, rejected.phase());
        assertEquals(PumpSessionData.REASON_COMMAND_ERROR, rejected.completionReason());
        assertEquals(0, rejected.activeDurationS());
        assertEquals(0, wateringDetailsRepository.count());
    }

    @Test
    void ambiguousPulseResumeErrorStopsImmediatelyAndKeepsCompletedRunTime() {
        Fixture fixture = fixture("pulse-start-error", true);
        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                4,
                null,
                true,
                2,
                1,
                3600,
                List.of()
        );
        PumpSessionData.View pulseStopping = advance(started, 3, true, true, List.of());
        PumpSessionData.View pause = advance(pulseStopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_PAUSE, pause.phase());
        assertEquals(2, pause.activeDurationS());
        doThrow(new DomainException("unavailable", "publisher unavailable"))
                .when(commandGateway)
                .publishStart(any(), any(), any(), any());

        PumpSessionData.View compensated = advance(pause, 2, true, false, List.of());

        assertEquals(PumpSessionData.PHASE_STOPPING, compensated.phase());
        assertEquals(PumpSessionData.REASON_COMMAND_ERROR, compensated.completionReason());
        assertEquals(2, compensated.activeDurationS());
        verify(commandGateway, times(2)).publishStop(any(), any(), any());
        PumpSessionData.View failed = advance(compensated, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_FAILED, failed.phase());
        assertEquals(2, failed.activeDurationS());
        assertEquals(0.002, wateringDetailsRepository.findAll().get(0).getWaterVolumeL());
    }

    @Test
    void publishedStartIsCompensatedWhenShadowUpdateFails() {
        Fixture fixture = fixture("start-compensation", true);
        doThrow(new DomainException("unavailable", "shadow unavailable"))
                .when(shadowStore)
                .updateFromStateAndPersist(any(), any(), any());

        assertThrows(DomainException.class, () -> start(
                fixture,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                3600,
                List.of()
        ));

        verify(commandGateway, times(1)).publishStart(any(), any(), any(), any());
        verify(commandGateway, times(1)).publishStop(any(), any(), any());
        PumpSessionData.View stopping = pumpFacade.currentSession(fixture.pump().getId());
        assertEquals(PumpSessionData.PHASE_STOPPING, stopping.phase());
        assertEquals(PumpSessionData.REASON_COMMAND_ERROR, stopping.completionReason());
    }

    @Test
    void pulseRestartIsCompensatedWhenShadowUpdateFails() {
        Fixture fixture = fixture("pulse-compensation", true);
        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                2,
                null,
                true,
                1,
                1,
                3600,
                List.of()
        );
        PumpSessionData.View pulseStopping = advance(started, 2, true, true, List.of());
        PumpSessionData.View pause = advance(pulseStopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_PAUSE, pause.phase());
        doThrow(new DomainException("unavailable", "shadow unavailable"))
                .when(shadowStore)
                .updateFromStateAndPersist(any(), any(), any());

        PumpSessionData.View compensated = advance(pause, 2, true, false, List.of());

        assertEquals(PumpSessionData.PHASE_STOPPING, compensated.phase());
        assertEquals(PumpSessionData.REASON_COMMAND_ERROR, compensated.completionReason());
        verify(commandGateway, times(2)).publishStart(any(), any(), any(), any());
        verify(commandGateway, times(2)).publishStop(any(), any(), any());
    }

    @Test
    void pulseStopFailureDoesNotCountTheFinishedSegmentTwice() {
        Fixture fixture = fixture("pulse-stop-error", true);
        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                4,
                null,
                true,
                2,
                1,
                3600,
                List.of()
        );
        doThrow(new DomainException("unavailable", "stop publisher unavailable"))
                .when(commandGateway)
                .publishStop(any(), any(), any());

        PumpSessionData.View stopping = advance(started, 3, true, true, List.of());

        assertEquals(PumpSessionData.PHASE_STOPPING, stopping.phase());
        assertEquals(PumpSessionData.REASON_COMMAND_ERROR, stopping.completionReason());
        assertEquals(2, stopping.activeDurationS());

        reset(commandGateway);
        when(commandGateway.getAck(any())).thenReturn(null);
        PumpSessionData.View failed = advance(stopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_FAILED, failed.phase());
        assertEquals(2, failed.activeDurationS());
        assertEquals(0.002, wateringDetailsRepository.findAll().get(0).getWaterVolumeL());
    }

    @Test
    void startedSessionSurvivesRollbackOfTheCallingTransaction() {
        Fixture fixture = fixture("outer-rollback", true);

        assertThrows(IllegalStateException.class, () -> transactionTemplate.executeWithoutResult(status -> {
            start(
                    fixture,
                    PumpSessionData.MODE_TIMED,
                    10,
                    null,
                    false,
                    null,
                    null,
                    3600,
                    List.of()
            );
            throw new IllegalStateException("rollback after published start");
        }));

        PumpSessionData.View active = pumpFacade.currentSession(fixture.pump().getId());
        assertEquals(PumpSessionData.PHASE_RUNNING, active.phase());
        verify(commandGateway, times(1)).publishStart(any(), any(), any(), any());
    }

    @Test
    void stopAckConfirmsSlotButOfflineUnknownKeepsItBlocked() {
        Fixture fixture = fixture("stop-ack", true);
        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                3600,
                List.of()
        );
        PumpSessionData.View stopping = pumpFacade.stopSession(fixture.pump().getId(), fixture.user());
        verify(commandGateway, times(1)).publishStop(any(), any(), any());
        PumpSessionData.View withoutConfirmation = pumpFacade.advanceSession(
                stopping.id(),
                new PumpSessionData.LeakProbe(null, null, null, List.of()),
                stopping.phaseStartedAt().plusSeconds(1)
        );
        assertEquals(PumpSessionData.PHASE_STOPPING, withoutConfirmation.phase());
        assertEquals(PumpSessionData.STATUS_ACTIVE, withoutConfirmation.status());
        verify(commandGateway, times(1)).publishStop(any(), any(), any());
        PumpSessionData.View firstRetry = advance(stopping, 16, true, true, List.of());
        verify(commandGateway, times(2)).publishStop(any(), any(), any());
        PumpSessionData.View beforeSecondRetry = advance(firstRetry, 30, true, true, List.of());
        verify(commandGateway, times(2)).publishStop(any(), any(), any());
        PumpSessionData.View secondRetry = advance(beforeSecondRetry, 31, true, true, List.of());
        verify(commandGateway, times(3)).publishStop(any(), any(), any());
        PumpSessionData.View stillBlocked = advance(secondRetry, 32, false, false, List.of());
        assertEquals(PumpSessionData.PHASE_STOPPING, stillBlocked.phase());
        assertEquals(PumpSessionData.STATUS_ACTIVE, stillBlocked.status());
        assertEquals(PumpSessionData.REASON_DEVICE_OFFLINE, stillBlocked.completionReason());
        assertTrue(pumpFacade.currentSession(fixture.pump().getId()) != null);

        when(commandGateway.getAck(stillBlocked.correlationId()))
                .thenReturn(new PumpAck(stillBlocked.correlationId(), "accepted", null, "idle", fixture.device().getDeviceId()));
        PumpSessionData.View confirmed = advance(stillBlocked, 1, false, false, List.of());
        assertEquals(PumpSessionData.PHASE_FAILED, confirmed.phase());
        assertNull(pumpFacade.currentSession(fixture.pump().getId()));
    }

    @Test
    void stopRetryPreservesCausalCompletionReason() {
        Fixture fixture = fixture("stop-reason", true);
        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                1,
                null,
                false,
                null,
                null,
                3600,
                List.of()
        );
        PumpSessionData.View stopping = advance(started, 2, true, true, List.of());
        assertEquals(PumpSessionData.REASON_DURATION, stopping.completionReason());

        PumpSessionData.View retried = advance(stopping, 16, true, true, List.of());
        assertEquals(PumpSessionData.REASON_DURATION, retried.completionReason());
        verify(commandGateway, times(2)).publishStop(any(), any(), any());

        PumpSessionData.View completed = advance(retried, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_COMPLETED, completed.phase());
        assertEquals(PumpSessionData.REASON_DURATION, completed.completionReason());
        assertEquals(PumpSessionData.REASON_DURATION,
                wateringDetailsRepository.findAll().get(0).getCompletionReason());
        assertEquals(1L, pumpFacade.boxStatistics(BOX_ID, "day", 10, null)
                .reasonCounts().get(PumpSessionData.REASON_DURATION));
    }

    @Test
    void nullableRateSkipsVolumeMetricAndDeviceSlotCoversAllChannels() {
        Fixture fixture = fixture("nullable-rate", true);
        PumpEntity secondPump = PumpEntity.create();
        secondPump.setDeviceId(fixture.device().getId());
        secondPump.setChannel(1);
        secondPump = pumpRepository.save(secondPump);

        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                1,
                null,
                false,
                null,
                null,
                null,
                List.of()
        );
        PumpEntity otherChannel = secondPump;
        assertThrows(DomainException.class, () -> pumpFacade.startSession(new PumpSessionData.Start(
                otherChannel.getId(),
                PumpSessionData.SOURCE_ADMIN_MANUAL,
                PumpSessionData.MODE_TIMED,
                1,
                null,
                false,
                null,
                null,
                targets(fixture, null, List.of()),
                null,
                null,
                null
        ), fixture.user()));

        PumpSessionData.View stopping = advance(started, 2, true, true, List.of());
        PumpSessionData.View done = advance(stopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_COMPLETED, done.phase());
        PlantJournalWateringDetailsEntity details = wateringDetailsRepository.findAll().get(0);
        assertNull(details.getWaterVolumeL());
        assertEquals(0, metricRepository.count());
        assertTrue(done.partialVolume());
        assertNull(done.knownVolumeL());
    }

    @Test
    void offlineDeviceCannotStart() {
        Fixture fixture = fixture("offline", false);
        assertThrows(DomainException.class, () -> start(
                fixture,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                3600,
                List.of()
        ));
        assertTrue(pumpFacade.listSessions(fixture.pump().getId(), 20, null).items().isEmpty());
    }

    @Test
    void wetStartIsRejectedForBothModesAndUnavailableSensorStopsUntilLeak() {
        Fixture fixture = fixture("wet-start", true);
        for (String mode : List.of(PumpSessionData.MODE_TIMED, PumpSessionData.MODE_UNTIL_LEAK)) {
            assertThrows(DomainException.class, () -> start(
                    fixture,
                    mode,
                    PumpSessionData.MODE_TIMED.equals(mode) ? 10 : null,
                    PumpSessionData.MODE_UNTIL_LEAK.equals(mode) ? 10 : null,
                    false,
                    null,
                    null,
                    3600,
                    List.of(new PumpSessionData.LeakTarget(
                            "wet",
                            2,
                            "ZIGBEE_DEVICE",
                            "0x2",
                            "water_leak",
                            "Wet sensor",
                            false,
                            true
                    ))
            ));
        }

        PumpSessionData.View active = start(
                fixture,
                PumpSessionData.MODE_UNTIL_LEAK,
                null,
                10,
                false,
                null,
                null,
                3600,
                List.of(leak(false))
        );
        PumpSessionData.View stopping = advance(
                active,
                1,
                true,
                true,
                List.of(new PumpSessionData.LeakState("leak:1", false, false))
        );
        assertEquals(PumpSessionData.PHASE_STOPPING, stopping.phase());
        assertEquals(PumpSessionData.REASON_SENSOR_UNAVAILABLE, stopping.completionReason());
        PumpSessionData.View failed = advance(stopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_FAILED, failed.phase());
    }

    @Test
    void untilLeakLimitAndZeroSecondManualStopAreJournaled() {
        Fixture limitFixture = fixture("limit", true);
        PumpSessionData.View untilLeak = start(
                limitFixture,
                PumpSessionData.MODE_UNTIL_LEAK,
                null,
                2,
                false,
                null,
                null,
                3600,
                List.of(leak(false))
        );
        PumpSessionData.View limitStopping = advance(untilLeak, 3, true, true, List.of(leakState(false)));
        assertEquals(PumpSessionData.REASON_LIMIT, limitStopping.completionReason());
        PumpSessionData.View limitDone = advance(limitStopping, 1, true, false, List.of(leakState(false)));
        assertEquals(PumpSessionData.PHASE_COMPLETED, limitDone.phase());
        assertEquals(2, limitDone.activeDurationS());

        Fixture zeroFixture = fixture("zero-stop", true);
        PumpSessionData.View zeroStarted = start(
                zeroFixture,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                3600,
                List.of()
        );
        PumpSessionData.View zeroStopping = pumpFacade.stopSession(zeroFixture.pump().getId(), zeroFixture.user());
        PumpSessionData.View zeroDone = pumpFacade.advanceSession(
                zeroStopping.id(),
                new PumpSessionData.LeakProbe(true, false, zeroStopping.phaseStartedAt().plusSeconds(1), List.of()),
                zeroStopping.phaseStartedAt().plusSeconds(1)
        );
        assertEquals(PumpSessionData.PHASE_COMPLETED, zeroDone.phase());
        assertEquals(0, zeroDone.activeDurationS());
        PlantJournalWateringDetailsEntity zeroDetails = wateringDetailsRepository.findAll().stream()
                .filter(item -> zeroDone.id().equals(item.getPumpSessionId()))
                .findFirst()
                .orElseThrow();
        assertEquals(0, zeroDetails.getDurationS());
        assertEquals(0.0, zeroDetails.getWaterVolumeL());
    }

    @Test
    void activeProbeAndSnapshotStayStableAfterPlantMutation() {
        Fixture fixture = fixture("snapshot", true);
        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                false,
                null,
                null,
                4321,
                List.of()
        );
        assertTrue(pumpFacade.listActiveSessionProbes().stream()
                .anyMatch(probe -> started.id().equals(probe.sessionId())));

        fixture.plant().setName("Changed current plant");
        plantRepository.save(fixture.plant());
        PumpSessionData.View snapshot = pumpFacade.currentSession(fixture.pump().getId());
        assertEquals("Box snapshot", snapshot.boxes().get(0).boxName());
        assertEquals("Plant snapshot", snapshot.boxes().get(0).plants().get(0).plantName());
        assertEquals(4321, snapshot.boxes().get(0).plants().get(0).rateMlPerHour());
    }

    @Test
    void manualStopDuringPulseStopCancelsResume() {
        Fixture fixture = fixture("pulse-manual", true);
        PumpSessionData.View started = start(
                fixture,
                PumpSessionData.MODE_TIMED,
                10,
                null,
                true,
                1,
                10,
                3600,
                List.of()
        );
        PumpSessionData.View pulseStopping = advance(started, 2, true, true, List.of());
        assertEquals(PumpSessionData.PHASE_STOPPING, pulseStopping.phase());
        PumpSessionData.View manualStopping = pumpFacade.stopSession(fixture.pump().getId(), fixture.user());
        assertEquals(PumpSessionData.REASON_MANUAL, manualStopping.completionReason());
        PumpSessionData.View done = advance(manualStopping, 1, true, false, List.of());
        assertEquals(PumpSessionData.PHASE_COMPLETED, done.phase());
        assertEquals(PumpSessionData.REASON_MANUAL, done.completionReason());
    }

    private PumpSessionData.View start(
            Fixture fixture,
            String mode,
            Integer durationS,
            Integer maxActiveDurationS,
            boolean pulse,
            Integer pulseRunS,
            Integer pulsePauseS,
            Integer rate,
            List<PumpSessionData.LeakTarget> leaks
    ) {
        return pumpFacade.startSession(new PumpSessionData.Start(
                fixture.pump().getId(),
                PumpSessionData.SOURCE_ADMIN_MANUAL,
                mode,
                durationS,
                maxActiveDurationS,
                pulse,
                pulseRunS,
                pulsePauseS,
                targets(fixture, rate, leaks),
                null,
                null,
                null
        ), fixture.user());
    }

    private List<PumpSessionData.BoxTarget> targets(
            Fixture fixture,
            Integer rate,
            List<PumpSessionData.LeakTarget> leaks
    ) {
        return List.of(new PumpSessionData.BoxTarget(
                BOX_ID,
                "Box snapshot",
                91,
                "Room snapshot",
                List.of(new PumpSessionData.PlantTarget(
                        fixture.plant().getId(),
                        fixture.plant().getName(),
                        rate,
                        fixture.userEntity().getId()
                )),
                leaks
        ));
    }

    private PumpSessionData.View advance(
            PumpSessionData.View current,
            int seconds,
            boolean online,
            boolean running,
            List<PumpSessionData.LeakState> leaks
    ) {
        return pumpFacade.advanceSession(
                current.id(),
                new PumpSessionData.LeakProbe(
                        online,
                        running,
                        current.phaseStartedAt().plusSeconds(seconds),
                        leaks
                ),
                current.phaseStartedAt().plusSeconds(seconds)
        );
    }

    private PumpSessionData.LeakTarget leak(boolean triggered) {
        return new PumpSessionData.LeakTarget(
                "leak:1",
                1,
                "ZIGBEE_DEVICE",
                "0x1",
                "water_leak",
                "Drain sensor",
                true,
                triggered
        );
    }

    private PumpSessionData.LeakState leakState(boolean triggered) {
        return new PumpSessionData.LeakState("leak:1", true, triggered);
    }

    private Fixture fixture(String suffix, boolean online) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        UserEntity user = userRepository.save(UserEntity.create(
                suffix + "@example.com",
                suffix,
                "admin",
                true,
                now,
                now
        ));
        DeviceEntity device = DeviceEntity.create();
        device.setDeviceId("session-" + suffix);
        device.setName("Session " + suffix);
        device.setUserId(user.getId());
        device.setLastSeen(online ? now : null);
        device = deviceRepository.save(device);
        PumpEntity pump = pumpService.ensureDefaultPump(device.getId());
        PlantEntity plant = PlantEntity.create();
        plant.setUserId(user.getId());
        plant.setName("Plant " + suffix);
        plant.setPlantedAt(now);
        plant = plantRepository.save(plant);
        return new Fixture(user, device, pump, plant, new AuthenticatedUser(user.getId(), "admin"));
    }

    private void clearDatabase() {
        jdbcTemplate.update("DELETE FROM plant_metric_samples");
        jdbcTemplate.update("DELETE FROM plant_journal_watering_details");
        jdbcTemplate.update("DELETE FROM plant_journal_photos");
        jdbcTemplate.update("DELETE FROM plant_journal_entries");
        jdbcTemplate.update("DELETE FROM pump_watering_session_leaks");
        jdbcTemplate.update("DELETE FROM pump_watering_session_plants");
        jdbcTemplate.update("DELETE FROM pump_watering_session_boxes");
        jdbcTemplate.update("DELETE FROM pump_watering_sessions");
        jdbcTemplate.update("DELETE FROM pump_plant_bindings");
        jdbcTemplate.update("DELETE FROM pumps");
        jdbcTemplate.update("DELETE FROM plants");
        jdbcTemplate.update("DELETE FROM device_state_last");
        jdbcTemplate.update("DELETE FROM devices");
        jdbcTemplate.update("DELETE FROM user_auth_identities");
        jdbcTemplate.update("DELETE FROM user_refresh_tokens");
        jdbcTemplate.update("DELETE FROM users");
    }

    private record Fixture(
            UserEntity userEntity,
            DeviceEntity device,
            PumpEntity pump,
            PlantEntity plant,
            AuthenticatedUser user
    ) {
    }
}
