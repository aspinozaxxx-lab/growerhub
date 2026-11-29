package ru.growerhub.backend.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import ru.growerhub.backend.common.config.security.JwtAuthFilter;
import ru.growerhub.backend.common.config.security.DeviceAuthFilter;

@Configuration
public class SecurityConfig {
    private final JwtAuthFilter jwtAuthFilter;
    private final DeviceAuthFilter deviceAuthFilter;

    public SecurityConfig(JwtAuthFilter jwtAuthFilter, DeviceAuthFilter deviceAuthFilter) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.deviceAuthFilter = deviceAuthFilter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/health").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/farm-node/*/report","/api/farm-node/*/grant","/api/farm-node/*/claim","/api/farm-node/*/settings","/api/farm-pair/redeem").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET,"/api/farm-node/*/release/*","/api/farm-node/*/snapshot/*").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.POST,"/api/farm-node/*/begin","/api/farm-node/*/enroll").permitAll()
                        .requestMatchers(
                                "/api/shop/catalog",
                                "/api/shop/requests",
                                "/api/notifications/telegram/webhook",
                                "/api/auth/login",
                                "/api/auth/refresh",
                                "/api/auth/logout",
                                "/api/auth/sso/**",
                                "/api/demo/start",
                                "/api/demo/refresh",
                                "/api/demo/logout"
                        ).permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll()
                );

        http.addFilterBefore(deviceAuthFilter, UsernamePasswordAuthenticationFilter.class);
        http.addFilterAfter(jwtAuthFilter, DeviceAuthFilter.class);
        return http.build();
    }
}
