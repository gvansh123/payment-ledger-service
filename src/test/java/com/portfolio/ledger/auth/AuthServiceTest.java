package com.portfolio.ledger.auth;

import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {
    @Mock
    UserRepository userRepository;
    @Mock
    PasswordEncoder passwordEncoder;
    @Mock
    JwtService jwtService;

    @InjectMocks
    AuthService authService;

    @Test
    void registrationNormalizesEmailAndNeverAcceptsClientRole() {
        when(userRepository.existsByEmail("person@example.com")).thenReturn(false);
        when(passwordEncoder.encode("a-long-password")).thenReturn("bcrypt-hash");
        when(userRepository.saveAndFlush(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(jwtService.createToken(any(User.class))).thenReturn(new JwtService.Token("jwt", 900));

        authService.register(new AuthService.RegisterRequest(" Person@Example.com ", "a-long-password"));

        ArgumentCaptor<User> userCaptor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).saveAndFlush(userCaptor.capture());
        assertEquals("person@example.com", userCaptor.getValue().getEmail());
        assertEquals("bcrypt-hash", userCaptor.getValue().getPasswordHash());
        assertEquals(com.portfolio.ledger.user.UserRole.CUSTOMER, userCaptor.getValue().getRole());
    }

    @Test
    void registrationRejectsAnExistingEmail() {
        when(userRepository.existsByEmail("person@example.com")).thenReturn(true);
        assertThrows(ConflictException.class, () -> authService.register(
                new AuthService.RegisterRequest("person@example.com", "a-long-password")));
    }

    @Test
    void registrationClassifiesOnlyTheEmailUniquenessRaceAsConflict() {
        when(userRepository.existsByEmail("person@example.com")).thenReturn(false);
        when(passwordEncoder.encode("a-long-password")).thenReturn("bcrypt-hash");
        var duplicate = new DataIntegrityViolationException("duplicate",
                postgresError("23505", "uq_users_email"));
        var unrelated = new DataIntegrityViolationException("other",
                postgresError("23505", "users_pkey"));
        when(userRepository.saveAndFlush(any(User.class))).thenThrow(duplicate, unrelated);
        var request = new AuthService.RegisterRequest("person@example.com", "a-long-password");

        assertEquals("EMAIL_ALREADY_REGISTERED",
                assertThrows(ConflictException.class, () -> authService.register(request)).getCode());
        assertSame(unrelated, assertThrows(DataIntegrityViolationException.class, () -> authService.register(request)));
    }

    @Test
    void loginUsesNormalizedEmailAndVerifiesPassword() {
        User user = new User("person@example.com", "bcrypt-hash", com.portfolio.ledger.user.UserRole.CUSTOMER);
        when(userRepository.findByEmail("person@example.com")).thenReturn(Optional.of(user));
        when(passwordEncoder.matches("a-long-password", "bcrypt-hash")).thenReturn(true);
        when(jwtService.createToken(user)).thenReturn(new JwtService.Token("jwt", 900));

        AuthService.AuthResponse response = authService.login(
                new AuthService.LoginRequest("Person@Example.com", "a-long-password"));

        assertEquals("jwt", response.accessToken());
    }

    private PSQLException postgresError(String state, String constraint) {
        return new PSQLException(new ServerErrorMessage(
                "SERROR\0C" + state + "\0Mlocalized message\0n" + constraint + "\0\0"));
    }
}
