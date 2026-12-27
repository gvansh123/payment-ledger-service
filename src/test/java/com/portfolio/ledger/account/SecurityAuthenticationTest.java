package com.portfolio.ledger.account;

import com.portfolio.ledger.audit.AuditService;
import com.portfolio.ledger.auth.JwtAuthenticationFilter;
import com.portfolio.ledger.auth.JwtService;
import com.portfolio.ledger.config.SecurityConfig;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({AccountController.class, ReconciliationController.class, SecurityAuthenticationTest.ErrorDispatchController.class})
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, AccountService.class,
        SecurityAuthenticationTest.TokenConfiguration.class, SecurityAuthenticationTest.ErrorDispatchController.class})
class SecurityAuthenticationTest {
    @Autowired MockMvc mvc;
    @Autowired JwtService jwtService;
    @MockitoBean UserRepository users;
    @MockitoBean AccountRepository accounts;
    @MockitoBean AuditService auditService;
    @MockitoBean LedgerEntryRepository ledgerEntries;
    @MockitoBean AccountReconciliationService reconciliation;
    @MockitoBean JournalReconciliationService journalReconciliation;

    private User customer;
    private User otherCustomer;
    private User admin;
    private Account ownAccount;
    private Account otherAccount;

    @BeforeEach
    void setUp() {
        customer = user(UserRole.CUSTOMER);
        otherCustomer = user(UserRole.CUSTOMER);
        admin = user(UserRole.ADMIN);
        ownAccount = account(customer);
        otherAccount = account(otherCustomer);
        when(users.findById(customer.getId())).thenReturn(Optional.of(customer));
        when(users.findById(admin.getId())).thenReturn(Optional.of(admin));
        when(accounts.findById(ownAccount.getId())).thenReturn(Optional.of(ownAccount));
        when(accounts.findById(otherAccount.getId())).thenReturn(Optional.of(otherAccount));
    }

    @Test
    void realCustomerTokenEnforcesAccountOwnership() throws Exception {
        String token = jwtService.createToken(customer).value();
        mvc.perform(get("/api/v1/accounts/{id}", ownAccount.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(ownAccount.getId().toString()));
        mvc.perform(get("/api/v1/accounts/{id}", otherAccount.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_ACCESS_DENIED"));
    }

    @Test
    void realTokensEnforceAdminAuthorization() throws Exception {
        when(reconciliation.reconcileAll()).thenReturn(List.of());
        mvc.perform(get("/api/v1/admin/reconciliation")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtService.createToken(admin).value()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/admin/reconciliation")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtService.createToken(customer).value()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        verify(reconciliation).reconcileAll();
    }

    @Test
    void missingInvalidAndExpiredTokensRemainUnauthorized() throws Exception {
        String expired = new JwtService(TokenConfiguration.secret, Duration.ofMinutes(-10))
                .createToken(customer).value();
        for (String token : List.of("invalid.token", expired)) {
            mvc.perform(get("/api/v1/accounts/{id}", ownAccount.getId())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
        mvc.perform(get("/api/v1/accounts/{id}", ownAccount.getId()))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        verify(users, never()).findById(any());
        verify(accounts, never()).findById(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"resource", "transaction"})
    void lookupResourceFailureReturnsSanitized503WithoutDispatchingToController(String failure) throws Exception {
        RuntimeException exception = failure.equals("resource")
                ? new DataAccessResourceFailureException("private database detail")
                : new CannotCreateTransactionException("private database detail");
        when(users.findById(customer.getId())).thenThrow(exception);
        String body = mvc.perform(get("/api/v1/accounts/{id}", ownAccount.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtService.createToken(customer).value()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.path").value("/api/v1/accounts/" + ownAccount.getId()))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains("private database detail"));
        verify(users).findById(customer.getId());
        verify(accounts, never()).findById(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"integrity", "transaction"})
    void otherLookupFailuresReturnSanitized500(String failure) throws Exception {
        RuntimeException exception = failure.equals("integrity")
                ? new DataIntegrityViolationException("private database detail")
                : new TransactionSystemException("private database detail");
        when(users.findById(customer.getId())).thenThrow(exception);
        String body = mvc.perform(get("/api/v1/accounts/{id}", ownAccount.getId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwtService.createToken(customer).value()))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains("private database detail"));
        verify(accounts, never()).findById(any());
    }

    @Test
    void internalErrorDispatchIsAllowedButDirectRequestIsNot() throws Exception {
        mvc.perform(get("/error")).andExpect(status().isUnauthorized());
        mvc.perform(get("/error").with(request -> {
            request.setDispatcherType(DispatcherType.ERROR);
            return request;
        }))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/admin/reconciliation").with(request -> {
            request.setDispatcherType(DispatcherType.ERROR);
            return request;
        })).andExpect(status().isUnauthorized());
    }

    private static User user(UserRole role) {
        User user = new User(UUID.randomUUID() + "@example.test", "test-hash", role);
        ReflectionTestUtils.setField(user, "id", UUID.randomUUID());
        return user;
    }

    private static Account account(User owner) {
        Account account = new Account("ACC" + UUID.randomUUID().toString().substring(0, 8), owner, "INR");
        ReflectionTestUtils.setField(account, "id", UUID.randomUUID());
        return account;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TokenConfiguration {
        private static final String secret = newSecret();

        @Bean
        JwtService jwtService() {
            return new JwtService(secret, Duration.ofMinutes(15));
        }

        private static String newSecret() {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            return Base64.getEncoder().encodeToString(bytes);
        }
    }

    @RestController
    static class ErrorDispatchController {
        @GetMapping("/error")
        String errorDispatch() {
            return "handled";
        }
    }
}
