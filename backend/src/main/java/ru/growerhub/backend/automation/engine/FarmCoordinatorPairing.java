package ru.growerhub.backend.automation.engine;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.contract.FarmExecutionData.JoinWindow;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.zigbee.contract.ZigbeePairing;

@Service
public class FarmCoordinatorPairing {
    private final Clock clock;
    private final Duration contactGap;
    private final Map<UUID, Peer> peers = new HashMap<>();
    private record Request(int seconds, Instant deadline, boolean delivered) {}
    private record Peer(UUID generation, long revision, Instant seen, ZigbeePairing bridge, Request request) {}

    public FarmCoordinatorPairing(Clock clock,
            @org.springframework.beans.factory.annotation.Value("${deployment.local.exchange-period}") Duration period) {
        this.clock = clock;
        this.contactGap = period.multipliedBy(2);
    }

    private boolean matches(Peer peer, FarmExecutionEntity farm, Instant now) {
        return peer != null && peer.generation.equals(farm.generation) && peer.revision == farm.revision
                && peer.seen.plus(contactGap).isAfter(now);
    }

    public synchronized ZigbeePairing status(FarmExecutionEntity farm, UUID coordinator, boolean recent) {
        var peer = peers.get(coordinator);
        var now = clock.instant();
        String state;
        if ("autonomous".equals(farm.mode)) state = "autonomous";
        else if (!"local".equals(farm.authority) || !"reliability".equals(farm.mode)) state = "transition";
        else if (!recent) state = "disconnected";
        else if (!matches(peer, farm, now)) state = "waiting";
        else return peer.bridge;
        return new ZigbeePairing(coordinator, state, null, null, null);
    }

    public synchronized void request(FarmExecutionEntity farm, UUID coordinator, int seconds, boolean recent) {
        var state = status(farm, coordinator, recent);
        if (!"online".equals(state.state()) || state.open() == null)
            throw new DomainException("conflict", "Сопряжение недоступно. Проверьте связь с домашним сервером и координатором");
        var peer = peers.get(coordinator);
        var now = clock.instant();
        if (peer.request != null && peer.request.deadline.isAfter(now))
            throw new DomainException("conflict", "Дождитесь подтверждения предыдущей команды сопряжения");
        peers.put(coordinator, new Peer(peer.generation, peer.revision, peer.seen, peer.bridge,
                new Request(seconds, now.plus(contactGap), false)));
    }

    public synchronized JoinWindow observe(FarmExecutionEntity farm, ZigbeePairing bridge) {
        var now = clock.instant();
        peers.values().removeIf(p -> !p.seen.plus(contactGap).isAfter(now));
        var id = bridge.coordinator();
        var peer = peers.get(id);
        Request request = matches(peer, farm, now) ? peer.request : null;
        JoinWindow delivery = null;
        if (request != null) {
            if (!request.deadline.isAfter(now) || !"online".equals(bridge.state()) || bridge.open() == null
                    || request.delivered && bridge.open() == (request.seconds > 0)) {
                request = null;
            } else if (!request.delivered) {
                delivery = new JoinWindow(id, request.seconds, Duration.between(now, request.deadline).toMillis());
                request = new Request(request.seconds, request.deadline, true);
            }
        }
        peers.put(id, new Peer(farm.generation, farm.revision, now, bridge, request));
        return delivery;
    }
}
