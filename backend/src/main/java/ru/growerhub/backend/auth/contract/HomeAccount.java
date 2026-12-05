package ru.growerhub.backend.auth.contract;

public record HomeAccount(Integer subject, String email, String username, boolean active, String offlineVerifier, String timezone) {
    public HomeAccount(Integer subject, String email, String username, boolean active, String offlineVerifier) {
        this(subject, email, username, active, offlineVerifier, null);
    }
    @Override public String toString() { return "HomeAccount[subject=" + subject + "]"; }
}
