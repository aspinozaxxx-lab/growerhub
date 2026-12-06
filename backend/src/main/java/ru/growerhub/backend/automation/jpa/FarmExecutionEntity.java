package ru.growerhub.backend.automation.jpa;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity @Table(name = "farm_execution")
public class FarmExecutionEntity {
    @Id public Integer farmId;
    @Column(nullable = false) public UUID generation;
    @Column(nullable = false) public String authority;
    @Column(nullable = false) public String mode;
    public long revision;
    public String linkHash;
    public Instant lastContact;
    public String homeOrigin;
    public long standbyEpoch;
    public String standbyPhase;
    public Instant standbySince;
    public Instant standbyUntil;
    public Instant standbyContact;
    public Instant standbyHeartbeat;
    public Instant standbySync;
    public boolean standbyWaterReady;
    public boolean homeSwitchCapable;
    public UUID handoffId;
    public Instant handoffAt;
    public String handoffRoute;
    public UUID acceptedChange;
    public String nodeToken;
    public boolean reportDue;
    public String checkpoint;
    public String readingCursor;
    public String pairingCodeHash;
    public Instant pairingCodeUntil;
    @Column(columnDefinition="TEXT") public String settingsBase;
    @Column(columnDefinition="TEXT") public String settingsConflicts;
}
