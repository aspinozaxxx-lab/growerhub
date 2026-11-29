package ru.growerhub.backend.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("deployment.local")
public record LocalFarmSettings(boolean enabled, boolean observeOnly) {}
