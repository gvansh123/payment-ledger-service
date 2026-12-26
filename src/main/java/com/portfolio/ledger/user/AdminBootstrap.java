package com.portfolio.ledger.user;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("local")
@ConditionalOnProperty(
        name = "app.admin-bootstrap.enabled",
        havingValue = "true"
)
public class AdminBootstrap implements CommandLineRunner {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;

    @Value("${app.admin-bootstrap.email}")
    private String email;

    @Value("${app.admin-bootstrap.password}")
    private String password;

    public AdminBootstrap(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    @Transactional
    public void run(String... args) {
        String normalizedEmail = email.trim().toLowerCase();

        var existingUser = userRepository.findByEmail(normalizedEmail);

        if (existingUser.isPresent()) {
            if (existingUser.get().getRole() != UserRole.ADMIN) {
                throw new IllegalStateException(
                        "Admin bootstrap email already belongs to a CUSTOMER"
                );
            }
            return;
        }

        User admin = new User(
                normalizedEmail,
                passwordEncoder.encode(password),
                UserRole.ADMIN
        );

        userRepository.save(admin);

        System.out.println("Local ADMIN account provisioned.");
    }
}
