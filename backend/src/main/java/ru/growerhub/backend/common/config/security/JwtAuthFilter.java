package ru.growerhub.backend.common.config.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import ru.growerhub.backend.auth.AuthFacade;
import ru.growerhub.backend.common.contract.ApiError;
import ru.growerhub.backend.common.contract.AuthenticatedUser;
import ru.growerhub.backend.user.UserFacade;
import ru.growerhub.backend.user.contract.AuthUser;

@Component
public class JwtAuthFilter extends OncePerRequestFilter {
    private static final String BEARER_PREFIX = "bearer ";
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/api/shop/catalog",
            "/api/shop/requests",
            "/api/notifications/telegram/webhook",
            "/api/auth/home/available", "/api/auth/home/start", "/api/auth/home/finish",
            "/api/auth/login",
            "/api/auth/refresh",
            "/api/auth/logout",
            "/api/demo/start",
            "/api/demo/refresh",
            "/api/demo/logout"
    );

    private static final Pattern FARM_POST = Pattern.compile(
            "/api/(?:farm-pair/redeem|farm-node/[1-9][0-9]*/(?:report|grant|claim|settings|begin|enroll|standby))");
    private static final Pattern FARM_GET = Pattern.compile(
            "/api/farm-node/[1-9][0-9]*/(?:release/(?:latest[.]json|[0-9a-f]{64}[.]tgz)|snapshot/(?:observation|handover))");

    public static boolean usesFarmCredentials(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) return false;
        return switch (request.getMethod()) {
            case "POST" -> FARM_POST.matcher(path).matches();
            case "GET" -> FARM_GET.matcher(path).matches();
            default -> false;
        };
    }

    private final AuthFacade authFacade;
    private final UserFacade userFacade;
    private final ObjectMapper objectMapper;

    public JwtAuthFilter(AuthFacade authFacade, UserFacade userFacade, ObjectMapper objectMapper) {
        this.authFacade = authFacade;
        this.userFacade = userFacade;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (SecurityContextHolder.getContext().getAuthentication() != null) {
            return true;
        }
        String path = request.getRequestURI();
        if (path == null || !path.startsWith("/api/")) {
            return true;
        }
        if (PUBLIC_PATHS.contains(path) || usesFarmCredentials(request)) {
            return true;
        }
        if (path.startsWith("/api/auth/sso/")) {
            return true;
        }
        return false;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (authorization == null || !authorization.toLowerCase(Locale.ROOT).startsWith(BEARER_PREFIX)) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Not authenticated", true);
            return;
        }

        String token = authorization.substring(BEARER_PREFIX.length()).trim();
        if (token.isEmpty()) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Not authenticated", true);
            return;
        }

        try {
            AuthenticatedUser demoUser = authFacade.authenticateDemoToken(token, request.getMethod(), request.getRequestURI());
            if (demoUser != null) {
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(demoUser, null, java.util.List.of()));
                filterChain.doFilter(request, response);
                return;
            }
        } catch (ru.growerhub.backend.common.contract.DomainException ex) {
            int status = "forbidden".equals(ex.getCode()) ? 403 : "too_many_requests".equals(ex.getCode()) ? 429 : 401;
            writeError(response, status, ex.getMessage(), status == 401);
            return;
        }
        Integer userId = authFacade.parseUserId(token);
        if (userId == null) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Ne udalos' raspoznavat' token", true);
            return;
        }

        AuthUser user = userFacade.getAuthUser(userId);
        if (user == null) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Polzovatel' ne najden", true);
            return;
        }
        if (!user.active()) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "Polzovatel' otkljuchen", false);
            return;
        }

        AuthenticatedUser principal = new AuthenticatedUser(user.id(), user.role());
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(principal, null, java.util.List.of());
        SecurityContextHolder.getContext().setAuthentication(authentication);
        filterChain.doFilter(request, response);
    }

    private void writeError(HttpServletResponse response, int status, String detail, boolean includeWwwAuth)
            throws IOException {
        SecurityContextHolder.clearContext();
        response.resetBuffer();
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        if (includeWwwAuth) {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        objectMapper.writeValue(response.getOutputStream(), new ApiError(detail));
        response.flushBuffer();
    }
}
