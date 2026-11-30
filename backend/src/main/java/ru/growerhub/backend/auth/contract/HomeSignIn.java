package ru.growerhub.backend.auth.contract;

import java.time.Instant;
import java.util.UUID;

public final class HomeSignIn {
    private HomeSignIn() {}
    public record Start(UUID generation, String challenge, String origin) {}
    public record RequestId(UUID id) {}
    public record Grant(UUID generation, UUID id, String code, String verifier) {
        @Override public String toString() { return "Grant[id=" + id + "]"; }
    }
    public record Approval(String farm, String origin, Instant expiresAt) {}
    public record BrowserStart(String url, String cookie) {
        @Override public String toString() { return "BrowserStart"; }
    }
    public record Finish(UUID id, String code) {}
    public interface Gateway {
        RequestId register(int farm, String link, Start request);
        HomeAccount redeem(int farm, String link, Grant grant);
    }
}
