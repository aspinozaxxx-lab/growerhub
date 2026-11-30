package ru.growerhub.backend.auth.engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.net.URI;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import ru.growerhub.backend.auth.contract.*;
import ru.growerhub.backend.auth.jpa.*;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.automation.contract.FarmExecutionData.*;
import ru.growerhub.backend.common.component.PasswordHasher;
import ru.growerhub.backend.common.config.security.PasswordPbkdf2Settings;
import ru.growerhub.backend.common.contract.*;

class HomeSignInTest {
    @Test void samePasswordWorksOfflineWithoutSendingTheCloudVerifier() {
        var hasher = new PasswordHasher(new PasswordPbkdf2Settings());
        var cloud = hasher.hash("test password");
        var generation = UUID.randomUUID();
        var verifier = hasher.forFarm(cloud,generation);
        assertTrue(hasher.verifyFarm("test password",verifier));
        assertFalse(hasher.verifyFarm("different password",verifier));
        assertFalse(hasher.verify("test password",verifier));
        assertFalse(verifier.contains(cloud.split("\\$")[4]));
        assertNotEquals(verifier,hasher.forFarm(cloud,UUID.randomUUID()));
        assertNull(hasher.forFarm(null,generation));
    }

    @Test void validatesCanonicalLanOrigin() {
        assertEquals("https://192.168.2.7:8443",ru.growerhub.backend.common.util.HomeWebOrigin.require("https://192.168.2.7:8443/"));
        for (String url:List.of("https://example.org","http://10.2.3.4","https://127.0.0.1","https://192.168.0.999",
                "https://192.168.1.3/path","https://user@192.168.1.3","https://192.168.1.3?return=test"))
            assertThrows(DomainException.class,()->ru.growerhub.backend.common.util.HomeWebOrigin.require(url));
    }

    @Test void onlyThePairedOwnerAndInitiatingBrowserCanCompleteTheFlow() {
        var provider = mock(ObjectProvider.class);
        var farms = mock(AutomationFacade.class);
        when(provider.getObject()).thenReturn(farms);
        var requests=mock(HomeLoginRequestRepository.class);
        var gateway=mock(HomeSignIn.Gateway.class);
        var auth=mock(AuthService.class);
        var clock=Clock.systemUTC();
        var service=new HomeSignInService(provider,requests,gateway,auth,clock,Duration.ofMinutes(5),4,
                URI.create("https://192.168.0.10:8443"), URI.create("https://growerhub.ru"));
        var gen=UUID.randomUUID();
        var node=new NodeWork(8,gen,"test-link","local","reliability",3L,null,false,null);
        when(farms.homeLoginNode()).thenReturn(new LoginNode(node,12));
        when(farms.verifyHomeLoginLink(8,"test-link",gen)).thenReturn(77);
        var owner=new AuthenticatedUser(77,"user");
        when(farms.verifyHomeLoginOwner(8,gen,owner)).thenReturn("test farm");
        var profile=new HomeAccount(77,"owner@example.invalid","owner",true,null);
        when(auth.farmOwner(77,gen)).thenReturn(profile);
        Map<UUID,HomeLoginRequestEntity> store=new HashMap<>();
        when(requests.save(any())).thenAnswer(i->{HomeLoginRequestEntity row=i.getArgument(0);store.put(row.id,row);return row;});
        when(requests.lock(any())).thenAnswer(i->Optional.ofNullable(store.get(i.getArgument(0))));
        when(requests.findById(any())).thenAnswer(i->Optional.ofNullable(store.get(i.getArgument(0))));
        doAnswer(i->{HomeLoginRequestEntity row=i.getArgument(0);store.remove(row.id);return null;}).when(requests).delete(any());
        when(gateway.register(eq(8),eq("test-link"),any())).thenAnswer(i->service.register(8,"test-link",i.getArgument(2)));
        when(gateway.redeem(eq(8),eq("test-link"),any())).thenAnswer(i->service.redeem(8,"test-link",i.getArgument(2)));
        var start=service.start();
        UUID id=UUID.fromString(start.cookie().substring(0,36));
        assertEquals("test farm",service.describe(id,owner).farm());
        assertThrows(DomainException.class,()->service.approve(id,new AuthenticatedUser(12,"admin")));
        var url=service.approve(id,owner);
        var finish=new HomeSignIn.Finish(id,url.substring(url.lastIndexOf('=')+1));
        assertThrows(DomainException.class,()->service.finish(id+"."+"x".repeat(43),finish));
        assertEquals(12,service.finish(start.cookie(),finish));
        verify(auth).receiveFarmOwner(12,profile);
        assertThrows(DomainException.class,()->service.finish(start.cookie(),finish));
        when(farms.homeLoginNode()).thenReturn(null);
        assertFalse(service.available());
        assertThrows(DomainException.class, service::start);
        verify(gateway,times(1)).register(anyInt(),anyString(),any());
    }
}
