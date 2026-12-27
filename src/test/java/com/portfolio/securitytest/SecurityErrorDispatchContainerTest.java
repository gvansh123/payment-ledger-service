package com.portfolio.securitytest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.portfolio.ledger.auth.JwtAuthenticationFilter;
import com.portfolio.ledger.auth.JwtService;
import com.portfolio.ledger.config.SecurityConfig;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = SecurityErrorDispatchContainerTest.Application.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SecurityErrorDispatchContainerTest {
    @Autowired TestRestTemplate client;
    @Autowired UserRepository users;
    @Autowired JwtService jwt;
    @Autowired JwtAuthenticationFilter filter;
    private User customer;
    private String token;

    @BeforeEach
    void setUp() {
        reset(users, jwt);
        customer = new User(UUID.randomUUID() + "@example.test", "hash", UserRole.CUSTOMER);
        ReflectionTestUtils.setField(customer, "id", UUID.randomUUID());
        token = jwt.createToken(customer).value();
        when(users.findById(customer.getId())).thenReturn(Optional.of(customer));
    }

    @Test
    void containerErrorDispatchPreservesStatusAndDoesNotReauthenticate() {
        ResponseEntity<String> response = get("/api/v1/test-error", token);
        assertEquals(418, response.getStatusCode().value());
        assertEquals("handled actual error dispatch", response.getBody());
        verify(jwt, times(1)).parseSubject(token);
        verify(users, times(1)).findById(customer.getId());
        assertEquals(401, get("/error", null).getStatusCode().value());
        assertEquals(401, get("/api/v1/test-error", "invalid.token").getStatusCode().value());
        assertEquals(401, get("/api/v1/test-error", null).getStatusCode().value());
    }

    @Test
    void lookupFailureIsSanitizedWithoutAnErrorRedispatch() {
        when(users.findById(customer.getId()))
                .thenThrow(new DataAccessResourceFailureException("private database detail"));
        ResponseEntity<String> response = get("/api/v1/test-error", token);
        assertEquals(503, response.getStatusCode().value());
        assertTrue(response.getBody().contains("AUTHENTICATION_SERVICE_UNAVAILABLE"));
        assertFalse(response.getBody().contains("private database detail"));
        verify(jwt, times(1)).parseSubject(token);
        verify(users, times(1)).findById(customer.getId());
    }

    @Test
    void serializerFailureWritesSanitizedProblemWithoutContainerErrorDispatch() throws Exception {
        when(users.findById(customer.getId()))
                .thenThrow(new DataAccessResourceFailureException("private database detail"));
        var originalMapper = ReflectionTestUtils.getField(filter, "objectMapper");
        var brokenMapper = mock(ObjectMapper.class);
        when(brokenMapper.writeValueAsString(any()))
                .thenThrow(new JsonProcessingException("private serializer detail") {});
        ReflectionTestUtils.setField(filter, "objectMapper", brokenMapper);
        try {
            ResponseEntity<String> response = get("/api/v1/test-error", token);
            assertEquals(503, response.getStatusCode().value());
            assertTrue(response.getHeaders().getContentType().isCompatibleWith(
                    org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON));
            var problem = new ObjectMapper().readTree(response.getBody());
            assertEquals(503, problem.get("status").asInt());
            assertEquals("ERROR_RESPONSE_UNAVAILABLE", problem.get("code").asText());
            assertFalse(response.getBody().contains("private"));
            verify(jwt, times(1)).parseSubject(token);
            verify(users, times(1)).findById(customer.getId());
        } finally {
            ReflectionTestUtils.setField(filter, "objectMapper", originalMapper);
        }
    }

    private ResponseEntity<String> get(String path, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        return client.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class,
            FlywayAutoConfiguration.class})
    @Import({SecurityConfig.class, TestController.class})
    static class Application {
        @Bean UserRepository users() {
            return mock(UserRepository.class);
        }

        @Bean JwtService jwt() {
            byte[] secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            return spy(new JwtService(Base64.getEncoder().encodeToString(secret), Duration.ofMinutes(15)));
        }

        @Bean JwtAuthenticationFilter filter(JwtService jwt, UserRepository users, ObjectMapper mapper) {
            return new JwtAuthenticationFilter(jwt, users, mapper);
        }
    }

    @RestController
    static class TestController {
        @GetMapping("/api/v1/test-error")
        void fail(HttpServletResponse response) throws IOException {
            response.sendError(418, "private application detail");
        }

        @GetMapping("/error")
        ResponseEntity<String> error(HttpServletRequest request) {
            if (request.getDispatcherType() != DispatcherType.ERROR) {
                throw new IllegalStateException("Expected container error dispatch");
            }
            int status = (Integer) request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
            return ResponseEntity.status(status).body("handled actual error dispatch");
        }
    }
}
