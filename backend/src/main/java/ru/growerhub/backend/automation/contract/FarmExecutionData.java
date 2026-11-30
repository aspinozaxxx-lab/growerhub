package ru.growerhub.backend.automation.contract;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.databind.node.ObjectNode;

public final class FarmExecutionData {
    private FarmExecutionData() {}
    public record Change(UUID id, String mode, Instant requestedAt, Instant applyAfter) {}
    public record Status(int farmId, boolean local, boolean observation, String authority, String mode,
                         long revision, Instant lastContact, List<Change> pending, List<Change> applying, boolean linked, List<String> localOnlyBoards) {}
    public record Plan(UUID id, String mode, long expectedRevision, Instant applyAfter) {}
    public record Snapshot(java.nio.file.Path file, String checksum) {}
    public record Pairing(int farmId, UUID generation, String token) {}
    public record Code(String code,Instant expiresAt) {}
    public interface PairingGateway { Pairing redeem(String code); }
    public record Transition(UUID change, UUID generation, long revision, String checkpoint) {}
    public record NodeWork(int farmId, UUID generation, String token, String authority, String mode, long revision, UUID applied, boolean reportDue, String checkpoint) {}
    public record LoginNode(NodeWork node, Integer ownerId) {}
    public record Policy(UUID id,String mode,long revision,List<String> devices) {}
    public record Recovery(UUID change,boolean oldExecutorDisconnected) {}
    public record SettingsExchange(UUID generation, ObjectNode base, ObjectNode current,
                                   List<ru.growerhub.backend.common.contract.FarmReading> readings) {
        public SettingsExchange(UUID generation, ObjectNode base, ObjectNode current) { this(generation, base, current, null); }
    }
    public record SettingsReceipt(UUID generation, ObjectNode changes, ObjectNode baseline, ObjectNode conflicts,
                                  ru.growerhub.backend.auth.contract.HomeAccount owner) {
        public SettingsReceipt(UUID generation, ObjectNode changes, ObjectNode baseline, ObjectNode conflicts) {
            this(generation, changes, baseline, conflicts, null);
        }
    }
    public record Resolution(String path,boolean useLocal,ObjectNode expected) {}
    public record Report(UUID generation, String mode, long revision, UUID appliedChange, List<String> commissionedBoards) {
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
