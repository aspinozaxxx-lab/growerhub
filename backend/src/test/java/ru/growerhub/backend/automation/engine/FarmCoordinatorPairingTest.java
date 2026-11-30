package ru.growerhub.backend.automation.engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.common.contract.DomainException;
import ru.growerhub.backend.zigbee.contract.ZigbeePairing;

class FarmCoordinatorPairingTest {
    private final Clock clock = mock(Clock.class);
    private final FarmCoordinatorPairing pairing = new FarmCoordinatorPairing(clock, Duration.ofSeconds(10));
    private final Instant start = Instant.parse("2026-01-12T12:00:00Z");
    private final UUID id = UUID.randomUUID();
    private final FarmExecutionEntity farm = new FarmExecutionEntity();

    FarmCoordinatorPairingTest() {
        farm.generation = UUID.randomUUID();
        farm.mode = "reliability";
        farm.authority = "local";
        when(clock.instant()).thenReturn(start);
    }

    private ZigbeePairing state(boolean open) {
        return new ZigbeePairing(id, "online", open, null, null);
    }

    @Test void dispatchesOnceAndWaitsForHardwareBeforeTheNextRequest() {
        pairing.observe(farm,state(false));
        pairing.request(farm,id,180,true);
        assertThrows(DomainException.class, () -> pairing.request(farm,id,180,true));
        when(clock.instant()).thenReturn(start.plusSeconds(11));
        var open = pairing.observe(farm,state(false));
        assertEquals(180,open.seconds());
        assertEquals(9000,open.validForMillis());
        assertNull(pairing.observe(farm,state(false)));
        assertFalse(pairing.status(farm,id,true).open());
        assertNull(pairing.observe(farm,state(true)));
        pairing.request(farm,id,0,true);
        assertEquals(0,pairing.observe(farm,state(true)).seconds());
    }

    @Test void dropsIntentAfterLossOfContactOrAuthority() {
        pairing.observe(farm,state(false));
        pairing.request(farm,id,180,true);
        when(clock.instant()).thenReturn(start.plusSeconds(21));
        assertNull(pairing.observe(farm,state(false)));
        pairing.request(farm,id,180,true);
        farm.revision++;
        assertNull(pairing.observe(farm,state(false)));
        pairing.request(farm,id,180,true);
        farm.generation = UUID.randomUUID();
        assertNull(pairing.observe(farm,state(false)));
        assertThrows(DomainException.class, () -> pairing.request(farm,id,180,false));
        assertThrows(DomainException.class, () -> pairing.request(farm,UUID.randomUUID(),180,true));
        farm.mode = "autonomous";
        assertEquals("autonomous",pairing.status(farm,id,true).state());
        assertThrows(DomainException.class, () -> pairing.request(farm,id,180,true));
    }
}
