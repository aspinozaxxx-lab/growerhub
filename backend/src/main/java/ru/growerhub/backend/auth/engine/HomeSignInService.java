package ru.growerhub.backend.auth.engine;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.growerhub.backend.auth.contract.*;
import ru.growerhub.backend.auth.jpa.*;
import ru.growerhub.backend.automation.AutomationFacade;
import ru.growerhub.backend.automation.contract.FarmExecutionData.LoginNode;
import ru.growerhub.backend.common.contract.*;

@Service
public class HomeSignInService {
    private final ObjectProvider<AutomationFacade> farms;
    private final HomeLoginRequestRepository requests;
    private final HomeSignIn.Gateway gateway;
    private final AuthService auth;
    private final Clock clock;
    private final Duration ttl;
    private final int limit;
    private final URI localOrigin;
    private final URI cloudOrigin;
    private final SecureRandom random = new SecureRandom();

    public HomeSignInService(ObjectProvider<AutomationFacade> farms, HomeLoginRequestRepository requests,
            HomeSignIn.Gateway gateway, AuthService auth, Clock clock, @Value("${deployment.local.login-ttl}") Duration ttl,
            @Value("${deployment.local.login-request-limit}") int limit, @Value("${server.publicBaseUrl}") URI localOrigin,
            @Value("${deployment.local.cloud-origin}") URI cloudOrigin) {
        this.farms=farms; this.requests=requests; this.gateway=gateway; this.auth=auth; this.clock=clock;
        this.ttl=ttl; this.limit=limit; this.localOrigin=localOrigin; this.cloudOrigin=cloudOrigin;
    }

    private DomainException unavailable() { return new DomainException("conflict","Запрос входа истёк или режим фермы изменился. Начните вход дома ещё раз"); }

    private LoginNode node() {
        var node = farms.getObject().homeLoginNode();
        if (node == null) throw unavailable();
        return node;
    }

    public boolean available() { return farms.getObject().homeLoginNode() != null; }

    private String secret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String text) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private static boolean matches(String value,String expected) {
        return value != null && value.matches("[A-Za-z0-9_-]{43}") && expected != null &&
                MessageDigest.isEqual(hash(value).getBytes(StandardCharsets.US_ASCII), expected.getBytes(StandardCharsets.US_ASCII));
    }

    static String lanOrigin(String text) {
        try {
            URI uri = URI.create(text);
            if (!"https".equals(uri.getScheme()) || uri.getUserInfo()!=null || uri.getRawQuery()!=null || uri.getRawFragment()!=null
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath())) || uri.getPort()==0 || uri.getPort()>65535)
                throw new IllegalArgumentException();
            String[] octets = uri.getHost().split("\\.",-1);
            if (octets.length!=4) throw new IllegalArgumentException();
            int[] ip = new int[4];
            for (int i=0; i<4; i++) {
                if (!octets[i].matches("0|[1-9][0-9]{0,2}") || (ip[i]=Integer.parseInt(octets[i]))>255)
                    throw new IllegalArgumentException();
            }
            if (!(ip[0]==10 || ip[0]==172 && ip[1]>=16 && ip[1]<=31 || ip[0]==192 && ip[1]==168))
                throw new IllegalArgumentException();
            return "https://"+String.join(".",octets)+(uri.getPort()>0 && uri.getPort()!=443 ? ":"+uri.getPort() : "");
        } catch (RuntimeException e) { throw new DomainException("bad_request","Для домашнего входа нужен HTTPS-адрес в локальной сети"); }
    }

    public HomeSignIn.BrowserStart start() {
        var home = node().node();
        String verifier = secret();
        var id = gateway.register(home.farmId(),home.token(),new HomeSignIn.Start(home.generation(),hash(verifier),lanOrigin(localOrigin.toString())));
        if (id == null || id.id() == null) throw unavailable();
        return new HomeSignIn.BrowserStart(cloudOrigin.resolve("/app/home-login/?request="+id.id()).toString(),id.id()+"."+verifier);
    }

    public HomeSignIn.RequestId register(int farm,String link,HomeSignIn.Start start) {
        if (start == null || start.generation()==null || start.challenge()==null || !start.challenge().matches("[A-Za-z0-9_-]{43}")) throw unavailable();
        var owner = farms.getObject().verifyHomeLoginLink(farm,link,start.generation());
        var now = clock.instant();
        requests.removeExpired(now);
        if (requests.countByFarmIdAndExpiresAtAfter(farm,now)>=limit)
            throw new DomainException("too_many_requests","Слишком много открытых запросов входа. Попробуйте позже");
        var row = new HomeLoginRequestEntity();
        row.id=UUID.randomUUID(); row.ownerId=owner; row.farmId=farm; row.generation=start.generation();
        row.challenge=start.challenge(); row.returnOrigin=lanOrigin(start.origin()); row.expiresAt=now.plus(ttl);
        requests.save(row);
        return new HomeSignIn.RequestId(row.id);
    }

    private HomeLoginRequestEntity current(UUID id) {
        var row = requests.lock(id).orElseThrow(this::unavailable);
        if (!row.expiresAt.isAfter(clock.instant())) throw unavailable();
        return row;
    }

    private String ownerFarm(HomeLoginRequestEntity row,AuthenticatedUser user) {
        if (user==null || user.isDemo() || !row.ownerId.equals(user.id())) throw new DomainException("not_found","Запрос входа не найден");
        return farms.getObject().verifyHomeLoginOwner(row.farmId,row.generation,user);
    }

    public HomeSignIn.Approval describe(UUID id,AuthenticatedUser user) {
        var row=requests.findById(id).orElseThrow(this::unavailable);
        if (!row.expiresAt.isAfter(clock.instant())) throw unavailable();
        return new HomeSignIn.Approval(ownerFarm(row,user),row.returnOrigin,row.expiresAt);
    }

    public String approve(UUID id,AuthenticatedUser user) {
        var initial = requests.findById(id).orElseThrow(this::unavailable);
        ownerFarm(initial,user);
        var row=current(id);
        if (row.codeHash!=null) throw unavailable();
        String code=secret();
        row.codeHash=hash(code);
        return row.returnOrigin+"/app/home-login/#request="+row.id+"&code="+code;
    }

    public HomeAccount redeem(int farm,String link,HomeSignIn.Grant grant) {
        if (grant==null || grant.id()==null || grant.generation()==null) throw unavailable();
        var owner=farms.getObject().verifyHomeLoginLink(farm,link,grant.generation());
        var row=current(grant.id());
        if (!row.ownerId.equals(owner) || row.farmId!=farm || !row.generation.equals(grant.generation())
                || !matches(grant.code(),row.codeHash) || !matches(grant.verifier(),row.challenge)) throw unavailable();
        var profile=auth.farmOwner(owner,grant.generation());
        if (!profile.active()) throw unavailable();
        requests.delete(row);
        return profile;
    }

    public int finish(String cookie,HomeSignIn.Finish body) {
        if (body==null || body.id()==null || body.code()==null || !body.code().matches("[A-Za-z0-9_-]{43}")
                || cookie==null || !cookie.matches("[a-f0-9-]{36}\\.[A-Za-z0-9_-]{43}") || !cookie.startsWith(body.id()+".")) throw unavailable();
        var current=node();
        var home=current.node();
        var profile=gateway.redeem(home.farmId(),home.token(),new HomeSignIn.Grant(home.generation(),body.id(),body.code(),cookie.substring(37)));
        if (profile==null || !profile.active()) throw unavailable();
        auth.receiveFarmOwner(current.ownerId(),profile);
        return current.ownerId();
    }
}
