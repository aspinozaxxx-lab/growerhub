package ru.growerhub.backend.api;

import java.time.Duration;
import java.util.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.growerhub.backend.auth.AuthFacade;
import ru.growerhub.backend.auth.contract.*;
import ru.growerhub.backend.common.contract.AuthenticatedUser;

@RestController
public class HomeSignInController {
    private static final String FLOW_COOKIE = "__Host-gh-home-flow";
    private final AuthFacade auth;
    private final Duration ttl;
    public HomeSignInController(AuthFacade auth,@Value("${deployment.local.login-ttl}") Duration ttl) {
        this.auth=auth; this.ttl=ttl;
    }

    private String cookie(String value,Duration duration) {
        return ResponseCookie.from(FLOW_COOKIE,value).secure(true).httpOnly(true).sameSite("Lax").path("/").maxAge(duration).build().toString();
    }

    @GetMapping("/api/auth/home/available")
    public Map<String,Boolean> available() { return auth.homeLoginOptions(); }

    @PostMapping(value="/api/auth/home/start",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> start() {
        var flow=auth.startHomeLogin();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE,cookie(flow.cookie(),ttl))
                .body(Map.of("url",flow.url()));
    }

    @PostMapping(value="/api/auth/home/finish",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> finish(@CookieValue(name=FLOW_COOKIE,required=false) String proof,@RequestBody HomeSignIn.Finish body,
            HttpServletRequest request,HttpServletResponse response) {
        auth.finishHomeLogin(proof,body,request,response);
        response.addHeader(HttpHeaders.SET_COOKIE,cookie("",Duration.ZERO));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/api/auth/home-approvals/{id}")
    public HomeSignIn.Approval describe(@PathVariable UUID id,@AuthenticationPrincipal AuthenticatedUser owner) {
        return auth.homeApproval(id,owner);
    }

    @PostMapping(value="/api/auth/home-approvals/{id}",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> approve(@PathVariable UUID id,@AuthenticationPrincipal AuthenticatedUser owner) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("url",auth.approveHomeLogin(id,owner)));
    }

    @PostMapping(value="/api/farm-node/{farm}/report",params="home-login=start")
    public HomeSignIn.RequestId register(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,@RequestBody HomeSignIn.Start start) {
        return auth.registerHomeLogin(farm,link,start);
    }

    @PostMapping(value="/api/farm-node/{farm}/report",params="home-login=redeem")
    public ResponseEntity<HomeAccount> redeem(@PathVariable int farm,@RequestHeader("X-Farm-Link") String link,@RequestBody HomeSignIn.Grant grant) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(auth.redeemHomeLogin(farm,link,grant));
    }
}
