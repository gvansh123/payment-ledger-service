package com.portfolio.ledger.auth;

import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.BadRequestException;
import com.portfolio.ledger.exception.UnauthorizedException;
import com.portfolio.ledger.exception.PostgresConstraintViolations;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
public class AuthService {
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        if (request.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
            throw new BadRequestException("PASSWORD_TOO_LONG_FOR_BCRYPT");
        }
        if (userRepository.existsByEmail(email)) {
            throw new ConflictException("EMAIL_ALREADY_REGISTERED");
        }

        User user = new User(email, passwordEncoder.encode(request.password()), UserRole.CUSTOMER);
        try {
            userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException exception) {
            if (PostgresConstraintViolations.isUniqueConstraint(exception, "uq_users_email")) {
                throw new ConflictException("EMAIL_ALREADY_REGISTERED");
            }
            throw exception;
        }
        return responseFor(user);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        User user = userRepository.findByEmail(email)
                .filter(candidate -> passwordEncoder.matches(request.password(), candidate.getPasswordHash()))
                .orElseThrow(() -> new UnauthorizedException("INVALID_CREDENTIALS"));
        return responseFor(user);
    }

    private AuthResponse responseFor(User user) {
        JwtService.Token token = jwtService.createToken(user);
        return new AuthResponse(token.value(), "Bearer", token.expiresInSeconds(), user.getId(), user.getEmail());
    }

    public record RegisterRequest(
            @jakarta.validation.constraints.Email @jakarta.validation.constraints.NotBlank
            @jakarta.validation.constraints.Size(max = 320) String email,
            @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(min = 12, max = 72)
            String password) {
    }

    public record LoginRequest(
            @jakarta.validation.constraints.Email @jakarta.validation.constraints.NotBlank String email,
            @jakarta.validation.constraints.NotBlank String password) {
    }

    public record AuthResponse(String accessToken, String tokenType, long expiresIn, java.util.UUID userId, String email) {
    }
}
