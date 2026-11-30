package ru.growerhub.backend.auth.jpa;

import java.time.Instant;
import java.util.UUID;
import jakarta.persistence.*;

@Entity
@Table(name = "auth_home_login_requests")
public class HomeLoginRequestEntity {
    @Id public UUID id;
    public Integer farmId;
    public UUID generation;
    public Integer ownerId;
    public String challenge;
    public String returnOrigin;
    public Instant expiresAt;
    public String codeHash;
}
