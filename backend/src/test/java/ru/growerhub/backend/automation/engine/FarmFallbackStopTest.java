package ru.growerhub.backend.automation.engine;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;
import ru.growerhub.backend.automation.jpa.FarmExecutionEntity;
import ru.growerhub.backend.automation.jpa.FarmExecutionRepository;
import ru.growerhub.backend.common.config.LocalFarmSettings;
import ru.growerhub.backend.common.contract.DomainException;

class FarmFallbackStopTest {
    @Test
    void onlyAStopFromAFreshFallbackRoutePassesTheCloudFence(@TempDir Path temp) {
        String topic="gh/dev/GROVIKA_TEST/cmd";
        var farms=mock(FarmExecutionRepository.class);
        var farm=new FarmExecutionEntity();
        farm.authority="local";
        farm.mode="reliability";
        when(farms.lockTarget(topic)).thenReturn(Optional.of(farm));
        var service=new FarmExecutionService(farms,null,null,null,null,new LocalFarmSettings(false,false),Clock.systemUTC(),temp.resolve("barrier"));
        var publish=mock(Runnable.class);
        assertThrows(DomainException.class,()->service.publish(topic,publish));
        assertThrows(DomainException.class,()->service.publish(topic,()->false,publish));
        service.publish(topic,()->true,publish);
        farm.mode="autonomous";
        assertThrows(DomainException.class,()->service.publish(topic,()->true,publish));
        verify(publish,times(1)).run();
    }
}
