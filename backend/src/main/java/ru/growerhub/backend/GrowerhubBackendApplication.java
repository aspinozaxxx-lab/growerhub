package ru.growerhub.backend;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
public class GrowerhubBackendApplication {

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnExpression("${spring.task.scheduling.enabled:true} && !${deployment.local.observe-only:false}")
    static class Scheduling {}

    public static void main(String[] args) {
        SpringApplication.run(GrowerhubBackendApplication.class, args);
    }
}
