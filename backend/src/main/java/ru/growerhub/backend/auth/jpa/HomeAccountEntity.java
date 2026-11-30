package ru.growerhub.backend.auth.jpa;

import jakarta.persistence.*;

@Entity
@Table(name = "auth_home_accounts")
public class HomeAccountEntity {
    @Id public Integer userId;
    public Integer cloudSubject;
    @Column(columnDefinition = "TEXT") public String offlineVerifier;
}
