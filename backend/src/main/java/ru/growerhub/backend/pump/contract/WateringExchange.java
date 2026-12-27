package ru.growerhub.backend.pump.contract;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class WateringExchange {
    private WateringExchange() {}

    public record Scope(int farmId, int ownerId, UUID generation, Set<String> routes,
                        Map<Integer, UUID> zones, Set<Integer> placedPlants) {
        public Scope(int farmId,int ownerId,UUID generation,Set<String> routes,Map<Integer,UUID> zones) {
            this(farmId,ownerId,generation,routes,zones,Set.of());
        }
    }
    public record Plant(UUID key, String name, Integer rate, Integer seconds, Double litres) {}
    public record Zone(UUID key, String name, String farmName, List<Plant> plants) {}
    public record Cycle(long id, String route, int channel, String ieee, String property, String label,
                        String source, String mode, String phase, String reason, int seconds,
                        Integer duration, Integer maximum, boolean pulse, Integer pulseRun, Integer pulsePause,
                        LocalDateTime start, LocalDateTime end, Double measured, Double planned,
                        Double ph, String fertilizers, boolean journal, String execution, List<Zone> zones) {}
    public record Live(UUID zone, String phase, LocalDateTime started, int seconds) {}
    public record Direct(int id, UUID plant, LocalDateTime at, int seconds, Double volume, Double ph, String fertilizers) {}
    public record Receipt(List<Long> sessions,List<Integer> direct) {
        public static final Receipt EMPTY=new Receipt(List.of(),List.of());
        public boolean empty() { return sessions.isEmpty() && direct.isEmpty(); }
    }
    public record Page(UUID generation, long revision, long epoch, List<Cycle> cycles, List<Live> live,
                       List<Long> accepted,List<Direct> direct,List<Integer> acceptedDirect) {
        public Page {
            if (direct==null) direct=List.of();
            if (acceptedDirect==null) acceptedDirect=List.of();
        }
        public Page(UUID generation,long revision,long epoch,List<Cycle> cycles,List<Live> live,List<Long> accepted) {
            this(generation,revision,epoch,cycles,live,accepted,List.of(),List.of());
        }
        public Receipt receipt() { return new Receipt(accepted,acceptedDirect); }
    }
}
