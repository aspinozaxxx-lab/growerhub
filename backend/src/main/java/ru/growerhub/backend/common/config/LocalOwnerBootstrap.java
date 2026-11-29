package ru.growerhub.backend.common.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import ru.growerhub.backend.user.UserFacade;

@Component
@ConditionalOnProperty(name = "deployment.local.enabled", havingValue = "true")
public class LocalOwnerBootstrap implements ApplicationRunner {
    private final UserFacade users;
    private final String email;
    private final String password;

    public LocalOwnerBootstrap(UserFacade users,
            @Value("${deployment.local.owner.email}") String email,
            @Value("${deployment.local.owner.password}") String password) {
        this.users = users;
        this.email = email;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!users.listUsers().isEmpty()) return;
        if (email.isBlank() || password.length() < 16)
            throw new IllegalStateException("Local owner credentials are required on first start");
        users.createUser(email, "GrowerHub", "admin", password);
    }
}
