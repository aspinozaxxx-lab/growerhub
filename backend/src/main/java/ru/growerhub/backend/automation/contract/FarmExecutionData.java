package ru.growerhub.backend.automation.contract;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.databind.node.ObjectNode;

public final class FarmExecutionData {
    private FarmExecutionData() {}
    public record Change(UUID id, String mode, Instant requestedAt, Instant applyAfter, Boolean keepLink) {
        public Change(UUID id, String mode, Instant requestedAt, Instant applyAfter) { this(id,mode,requestedAt,applyAfter,null); }
    }
    public record Status(int farmId, boolean local, boolean observation, String authority, String mode,
                         long revision, Instant lastContact, List<Change> pending, List<Change> applying, boolean linked, List<String> localOnlyBoards,
                         String connection, String homeUrl, StandbyStatus standby, boolean homeSwitchCapable) {}
    public record StandbyStatus(String executor, Instant lastContact) {}
    public record StandbyRequest(UUID generation, long revision, long epoch, String action, ObjectNode runtime) {}
    public record StandbyReceipt(long epoch, String phase, int leaseSeconds, ObjectNode runtime) {}
    public record WaterIntent(String route,String ieee,String property,String on,String off,int channel,
            java.time.LocalDateTime start,java.time.LocalDateTime phaseStart,String source,String mode,int seconds,
            Integer duration,Integer maximum,boolean pulse,Integer pulseRun,Integer pulsePause,String key,int pending,List<Integer> boxIds) {}
    public record WaterBoundary(Instant since,String route,long revision,boolean reserve) {
        public WaterBoundary(Instant since,String route,long revision) { this(since,route,revision,false); }
    }
    public record Plan(UUID id, String mode, long expectedRevision, Instant applyAfter, Boolean keepLink) {
        public Plan(UUID id,String mode,long expectedRevision,Instant applyAfter) { this(id,mode,expectedRevision,applyAfter,null); }
    }
    public record HandoffRequest(UUID generation, UUID change, long revision, String step, ObjectNode runtime) {}
    public record HandoffReceipt(Receipt status, ObjectNode runtime) {}
    public record HandoffWork(Instant since,String route,List<String> boards) {}
    public record Snapshot(java.nio.file.Path file, String checksum) {}
    public record Pairing(int farmId, UUID generation, String token) {}
    public record Code(String code,Instant expiresAt) {}
    public interface PairingGateway { Pairing redeem(String code); }
    public record Transition(UUID change, UUID generation, long revision, String checkpoint) {}
    public record NodeWork(int farmId, UUID generation, String token, String authority, String mode, long revision, UUID applied, boolean reportDue, String checkpoint) {}
    public record LoginNode(NodeWork node, Integer ownerId) {}
    public record Policy(UUID id,String mode,long revision,List<String> devices) {}
    public record Recovery(UUID change,boolean oldExecutorDisconnected) {}
    public record SettingsExchange(UUID generation, ObjectNode base, ObjectNode current) {}
    public record SettingsReceipt(UUID generation, ObjectNode changes, ObjectNode baseline, ObjectNode conflicts) {}
    public record ActivityPart(List<AutomationData.ScenarioState> states,List<AutomationData.ActionLog> actions,
                               java.util.Map<Integer,String> roles) {}
    public record RuleActivity(int revision, String reason, UUID tag, List<RuleData.Run> events) {}
    public record Activity(UUID generation,long revision,long epoch,ActivityPart room,
                           java.util.Map<UUID,ActivityPart> zones,java.util.Map<UUID,RuleActivity> rules) {}
    public record ActivityReceipt(java.util.Map<UUID,UUID> tags) {}
    public record Observations(UUID generation, List<ru.growerhub.backend.common.contract.FarmReading> readings,
                               Long revision, List<ru.growerhub.backend.zigbee.contract.ZigbeePairing> coordinators) {
        public Observations(UUID generation, List<ru.growerhub.backend.common.contract.FarmReading> readings) {
            this(generation, readings, null, List.of());
        }
    }
    public record Channel(UUID coordinator, String ieee, String property, String scopeType, String scopeId, String role) {}
    public record ChannelState(Channel channel, ControlData.Status status) {}
    public record DevicePoll(UUID generation, long revision, List<ChannelState> states) {}
    public record DeviceCommand(UUID id, Channel channel, Object value, Integer ttl, UUID release, Integer demandRevision) {}
    public record DeviceDelivery(DeviceCommand command, long validForMillis) {}
    public record DeviceBatch(UUID generation, long revision, List<DeviceDelivery> commands) {}
    public record DeviceAnswer(UUID id, ControlData.Status status, String error) {}
    public record DeviceAck(UUID generation, long revision, DeviceAnswer answer) {}

    public static <T> T await(java.util.concurrent.CompletableFuture<T> result) {
        try { return result.join(); }
        catch (java.util.concurrent.CompletionException ex) {
            if (ex.getCause() instanceof ru.growerhub.backend.common.contract.DomainException domain) throw domain;
            throw new ru.growerhub.backend.common.contract.DomainException("unavailable","Домашний сервер не подтвердил команду. Проверьте состояние устройства");
        }
    }
    public record JoinWindow(UUID coordinator, int seconds, long validForMillis) {}
    public record InventoryRequest(UUID coordinator, String hash) {}
    public record InventoryPage(UUID generation, long revision, InventoryRequest inventory,
                                List<java.util.Map<String,Object>> devices, boolean last) {}
    public record ObservationReceipt(UUID generation, ru.growerhub.backend.auth.contract.HomeAccount owner,
                                     Long revision, List<JoinWindow> windows, List<InventoryRequest> inventories) {
        public ObservationReceipt(UUID generation, ru.growerhub.backend.auth.contract.HomeAccount owner) {
            this(generation, owner, null, List.of(), List.of());
        }
    }
    public record PairingCoordinator(ru.growerhub.backend.zigbee.contract.ZigbeeCoordinatorSummary coordinator,
                                     ru.growerhub.backend.zigbee.contract.ZigbeePairing homePairing) {}

    public record Resolution(String path,boolean useLocal,ObjectNode expected) {}
    public record Report(UUID generation, String mode, long revision, UUID appliedChange, List<String> commissionedBoards, String homeOrigin, Boolean switchCapable) {
        public Report(UUID generation, String mode, long revision, UUID appliedChange, List<String> boards,String origin) {
            this(generation,mode,revision,appliedChange,boards,origin,null);
        }
        public Report(UUID generation, String mode, long revision, UUID appliedChange, List<String> boards) {
            this(generation, mode, revision, appliedChange, boards, null);
        }
        public Report(UUID generation, String mode, long revision, UUID appliedChange) {
            this(generation, mode, revision, appliedChange, List.of());
        }
    }
    public record Receipt(UUID generation, String authority, String mode, long revision,
                          Instant receivedAt, List<Change> pending, List<String> registeredBoards) {
        public Receipt(UUID generation, String authority, String mode, long revision, Instant receivedAt, List<Change> pending) {
            this(generation, authority, mode, revision, receivedAt, pending, List.of());
        }
    }
}
