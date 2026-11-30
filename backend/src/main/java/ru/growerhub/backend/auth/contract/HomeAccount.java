package ru.growerhub.backend.auth.contract;

public record HomeAccount(Integer subject, String email, String username, boolean active, String offlineVerifier) {
    @Override public String toString() { return "HomeAccount[subject=" + subject + "]"; }
}
