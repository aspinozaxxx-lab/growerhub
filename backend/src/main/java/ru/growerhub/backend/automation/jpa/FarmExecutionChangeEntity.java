package ru.growerhub.backend.automation.jpa;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity @Table(name = "farm_execution_changes")
public class FarmExecutionChangeEntity {
    @Id public UUID id;
    @Column(nullable = false) public Integer farmId;
    @Column(nullable = false) public UUID generation;
    @Column(nullable = false) public String mode;
    public long baseRevision;
    public Boolean keepLink;
    @Column(nullable = false) public String status;
    @Column(nullable = false) public Instant requestedAt;
    @Column(nullable = false) public Instant applyAfter;
}
