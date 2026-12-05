package ru.growerhub.backend.automation.engine;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.automation.contract.ControlData.Status;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.common.contract.DomainException;

@Service
public class FarmManualCommands {
    private final Clock clock;
    private final Duration lifetime;
    private final int limit;
    private final Map<Integer, Peer> peers = new HashMap<>();

    private record Pending(DeviceCommand command, Instant deadline, CompletableFuture<DeviceAnswer> answer) {}
    private record Peer(UUID generation, long revision, Instant seen, Map<Channel,Status> states,
                        LinkedHashMap<UUID,Pending> pending, Set<UUID> delivered) {}

    public FarmManualCommands(Clock clock, @Value("${deployment.local.exchange-period}") Duration period,
                              @Value("${deployment.local.command-limit}") int limit) {
        this.clock = clock;
        this.lifetime = period.multipliedBy(2);
        this.limit = limit;
    }

    private boolean matches(Peer peer, FarmExecutionEntity farm) {
        return peer != null && peer.revision == farm.revision && peer.generation.equals(farm.generation)
                && "local".equals(farm.authority) && "reliability".equals(farm.mode);
    }

    private synchronized void expire(Instant now) {
        peers.values().removeIf(peer -> {
            boolean offline = !peer.seen.plus(lifetime).isAfter(now);
            peer.pending.values().removeIf(entry -> {
                if (!offline && entry.deadline.isAfter(now)) return false;
                entry.answer.completeExceptionally(unavailable());
                peer.delivered.remove(entry.command.id());
                return true;
            });
            return offline;
        });
    }

    private DomainException unavailable() {
        return new DomainException("unavailable","Домашний сервер не подтвердил команду. Проверьте связь и состояние устройства");
    }

    public synchronized CompletableFuture<DeviceAnswer> submit(FarmExecutionEntity farm, DeviceCommand command) {
        var now = clock.instant();
        expire(now);
        var peer = peers.get(farm.farmId);
        if (!matches(peer, farm)) throw unavailable();
        var prior = peer.pending.get(command.id());
        if (prior != null) {
            if (!prior.command.equals(command)) throw new DomainException("conflict","Этот запрос уже использован для другой команды");
            return prior.answer;
        }
        if (peer.pending.size() >= limit) throw new DomainException("conflict","Дождитесь выполнения предыдущих команд");
        var answer = new CompletableFuture<DeviceAnswer>();
        answer.orTimeout(lifetime.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        peer.pending.put(command.id(), new Pending(command, now.plus(lifetime), answer));
        return answer;
    }

    public synchronized List<DeviceDelivery> poll(FarmExecutionEntity farm, Map<Channel,Status> states) {
        var now = clock.instant();
        expire(now);
        var peer = peers.get(farm.farmId);
        if (!matches(peer, farm)) {
            if (peer != null) peer.pending.values().forEach(p -> p.answer.completeExceptionally(unavailable()));
            peer = new Peer(farm.generation, farm.revision, now, new HashMap<>(states), new LinkedHashMap<>(), new HashSet<>());
        } else peer = new Peer(peer.generation, peer.revision, now, new HashMap<>(states), peer.pending, peer.delivered);
        peers.put(farm.farmId, peer);
        var result = new ArrayList<DeviceDelivery>();
        for (var pending : peer.pending.values()) {
            if (!pending.answer.isDone() && peer.delivered.add(pending.command.id()))
                result.add(new DeviceDelivery(pending.command, Duration.between(now,pending.deadline).toMillis()));
        }
        return result;
    }

    public synchronized void complete(FarmExecutionEntity farm, DeviceAnswer answer) {
        var now = clock.instant();
        expire(now);
        var peer = peers.get(farm.farmId);
        if (!matches(peer,farm) || !peer.delivered.contains(answer.id())) return;
        var pending = peer.pending.get(answer.id());
        if (pending == null || !pending.deadline.isAfter(now)) return;
        if (answer.error() != null) pending.answer.completeExceptionally(new DomainException("conflict",answer.error()));
        else {
            if (answer.status()!=null) peer.states.put(pending.command.channel(),answer.status());
            pending.answer.complete(answer);
        }
    }

    public synchronized Status state(FarmExecutionEntity farm, Channel channel) {
        var peer = peers.get(farm.farmId);
        return matches(peer, farm) && peer.seen.plus(lifetime).isAfter(clock.instant()) ? peer.states.get(channel) : null;
    }
}
