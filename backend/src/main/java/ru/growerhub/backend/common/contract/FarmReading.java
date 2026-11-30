package ru.growerhub.backend.common.contract;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDateTime;

public record FarmReading(String route, String ieee, LocalDateTime observedAt, JsonNode state, String availability) {
    public String key() { return route + "/" + (ieee == null ? "" : ieee); }
}
