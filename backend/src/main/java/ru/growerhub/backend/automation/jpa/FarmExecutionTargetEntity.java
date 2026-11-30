package ru.growerhub.backend.automation.jpa;

import jakarta.persistence.*;

@Entity @Table(name = "farm_execution_targets")
public class FarmExecutionTargetEntity {
    @Id public String topicBase;
    @Column(nullable = false) public Integer farmId;
    @Column(nullable = false) public boolean localOnly;
    public String inventoryHash;
}
