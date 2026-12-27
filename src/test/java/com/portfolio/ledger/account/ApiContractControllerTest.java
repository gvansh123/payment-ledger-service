package com.portfolio.ledger.account;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ledger.auth.AuthController;
import com.portfolio.ledger.auth.AuthService;
import com.portfolio.ledger.auth.JwtAuthenticationFilter;
import com.portfolio.ledger.auth.JwtService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.config.SecurityConfig;
import com.portfolio.ledger.config.OpenApiConfig;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.exception.NotFoundException;
import com.portfolio.ledger.transfer.TransferController;
import com.portfolio.ledger.transfer.TransferResponse;
import com.portfolio.ledger.transfer.TransferService;
import com.portfolio.ledger.transfer.TransferStatus;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import jakarta.validation.constraints.Positive;
import jakarta.persistence.OptimisticLockException;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.configuration.SpringDocPageableConfiguration;
import org.springdoc.core.configuration.SpringDocSecurityConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.TransactionSystemException;
import jakarta.persistence.PersistenceException;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.postgresql.util.PSQLState;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.ErrorResponseException;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({AuthController.class, AccountController.class, OpeningBalanceController.class,
        TransferController.class, ReconciliationController.class, ApiContractControllerTest.InvalidResponseController.class})
@ImportAutoConfiguration({SpringDocConfiguration.class, SpringDocWebMvcConfiguration.class,
        SpringDocPageableConfiguration.class, SpringDocSecurityConfiguration.class, SpringDocConfigProperties.class})
@Import({SecurityConfig.class, JwtAuthenticationFilter.class, OpenApiConfig.class,
        ApiContractControllerTest.InvalidResponseController.class})
class ApiContractControllerTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockitoBean AuthService authService;
    @MockitoBean AccountService accountService;
    @MockitoBean OpeningBalanceService openingBalanceService;
    @MockitoBean TransferService transferService;
    @MockitoBean AccountReconciliationService reconciliationService;
    @MockitoBean JournalReconciliationService journalReconciliationService;
    @MockitoBean JwtService jwtService;
    @MockitoBean UserRepository userRepository;

    private final UserPrincipal admin =
            new UserPrincipal(UUID.randomUUID(), "admin@example.test", "hash", UserRole.ADMIN);
    private final UserPrincipal customer =
            new UserPrincipal(UUID.randomUUID(), "customer@example.test", "hash", UserRole.CUSTOMER);

    @Test
    void bothIdempotentEndpointsRejectMissingBlankAndOversizedKeys() throws Exception {
        String transferBody = """
                {"sourceAccountId":"ACC1","destinationAccountId":"ACC2","amount":1,"currency":"INR"}
                """;
        String openingPath = "/api/v1/admin/accounts/" + UUID.randomUUID() + "/opening-balance";
        for (String key : new String[] {" ", "x".repeat(256)}) {
            mvc.perform(post("/api/v1/transfers").with(user(admin)).header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON).content(transferBody))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
            mvc.perform(post(openingPath).with(user(admin)).header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        mvc.perform(post("/api/v1/transfers").with(user(admin))
                        .contentType(MediaType.APPLICATION_JSON).content(transferBody))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(post(openingPath).with(user(admin))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        verify(transferService, never()).create(any(), any(), any());
        verify(openingBalanceService, never()).open(any(), any(), any(), any());
    }

    @Test
    void malformedJsonIdentifiersAndPaginationReturnValidationProblems() throws Exception {
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/api/v1/transfers/not-a-uuid").with(user(customer)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/api/v1/transfers").with(user(customer)).param("page", "not-a-number"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void unsupportedMethodsKeepTheirStatusAndAllowHeader() throws Exception {
        mvc.perform(put("/api/v1/transfers").with(user(customer)))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists("Allow"))
                .andExpect(jsonPath("$.code").value("HTTP_405"));
    }

    @Test
    void defaultAndMaximumPageSizesReachTheTransferService() throws Exception {
        PageRequest defaultPage = PageRequest.of(0, 20);
        PageRequest maximumPage = PageRequest.of(1, 100);
        when(transferService.list(customer, defaultPage)).thenReturn(Page.empty(defaultPage));
        when(transferService.list(customer, maximumPage)).thenReturn(Page.empty(maximumPage));
        mvc.perform(get("/api/v1/transfers").with(user(customer)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.size").value(20));
        mvc.perform(get("/api/v1/transfers").with(user(customer)).param("page", "1").param("size", "100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.size").value(100));
    }

    @Test
    void jpaPaginationRejectsOffsetsThatCannotBeRepresented() throws Exception {
        mvc.perform(get("/api/v1/transfers").with(user(customer))
                        .param("page", "2147483647").param("size", "100"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_PAGE_REQUEST"));
        mvc.perform(get("/api/v1/accounts/ACC1/statement").with(user(customer))
                        .param("page", "2147483647").param("size", "100"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_PAGE_REQUEST"));
        verify(transferService, never()).list(any(), any());
        verify(accountService, never()).statement(any(), any(), any());

        PageRequest large = PageRequest.of(Integer.MAX_VALUE, 100);
        when(journalReconciliationService.reconcile(large)).thenReturn(Page.empty(large));
        mvc.perform(get("/api/v1/admin/reconciliation/journals").with(user(admin))
                        .param("page", "2147483647").param("size", "100"))
                .andExpect(status().isOk());
    }

    @Test
    void securityErrorsIncludeStableCodesWithoutExposingCredentials() throws Exception {
        mvc.perform(get("/api/v1/accounts"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.path").value("/api/v1/accounts"));
        mvc.perform(get("/api/v1/admin/reconciliation").with(user(customer)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("ACCESS_DENIED"))
                .andExpect(jsonPath("$.path").value("/api/v1/admin/reconciliation"));
    }

    @Test
    void authenticationResponseContainsTokenButNotPasswordOrHash() throws Exception {
        when(authService.login(any())).thenReturn(
                new AuthService.AuthResponse("test-token", "Bearer", 900, customer.id(), customer.email()));
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"customer@example.test\",\"password\":\"example-password\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("test-token"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.passwordHash").doesNotExist());
    }

    @Test
    void businessAndUnexpectedFailuresDoNotLeakInternalDetails() throws Exception {
        UUID missing = UUID.randomUUID();
        UUID broken = UUID.randomUUID();
        UUID forbidden = UUID.randomUUID();
        when(transferService.get(customer, missing)).thenThrow(new NotFoundException("TRANSFER_NOT_FOUND"));
        when(transferService.get(customer, broken)).thenThrow(new IllegalStateException("private database detail"));
        when(transferService.get(customer, forbidden)).thenThrow(new ForbiddenException("TRANSFER_ACCESS_DENIED"));
        mvc.perform(get("/api/v1/transfers/{id}", missing).with(user(customer)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("TRANSFER_NOT_FOUND"));
        mvc.perform(get("/api/v1/transfers/{id}", forbidden).with(user(customer)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("TRANSFER_ACCESS_DENIED"));
        String body = mvc.perform(get("/api/v1/transfers/{id}", broken).with(user(customer)))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains("private database detail"));
    }

    @Test
    void invalidControllerReturnIsAServerError() throws Exception {
        mvc.perform(get("/test-invalid-return").with(user(customer)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }

    @Test
    void optimisticLockWithoutProvenRollbackRemainsAServerError() throws Exception {
        UUID raced = UUID.randomUUID();
        UUID jpaRaced = UUID.randomUUID();
        UUID broken = UUID.randomUUID();
        when(transferService.get(customer, raced))
                .thenThrow(new ObjectOptimisticLockingFailureException("Account", raced, postgresRollback()));
        when(transferService.get(customer, jpaRaced))
                .thenThrow(new OptimisticLockException("private persistence detail", postgresRollback()));
        when(transferService.get(customer, broken))
                .thenThrow(new DataIntegrityViolationException("private database detail"));
        mvc.perform(get("/api/v1/transfers/{id}", raced).with(user(customer)))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        mvc.perform(get("/api/v1/transfers/{id}", jpaRaced).with(user(customer)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        mvc.perform(get("/api/v1/transfers/{id}", broken).with(user(customer)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }

    @Test
    void wrappedOptimisticFailuresWithUnprovenRollbackRemainServerErrors() throws Exception {
        UUID wrapped = UUID.randomUUID();
        UUID nested = UUID.randomUUID();
        UUID integrity = UUID.randomUUID();
        UUID transaction = UUID.randomUUID();
        UUID ambiguous = UUID.randomUUID();
        UUID unrelated = UUID.randomUUID();
        UUID uncertainRollback = UUID.randomUUID();
        UUID connectionFailure = UUID.randomUUID();
        UUID directUnproven = UUID.randomUUID();
        UUID cycle = UUID.randomUUID();
        UUID unconfirmedSql = UUID.randomUUID();
        when(transferService.get(customer, wrapped)).thenThrow(new TransactionSystemException("private",
                new IllegalStateException("private", new OptimisticLockException("private", postgresRollback()))));
        SQLException batch = new SQLException("batch wrapper");
        batch.setNextException(postgresRollback());
        when(transferService.get(customer, nested)).thenThrow(new TransactionSystemException("private",
                new PersistenceException("private", new ObjectOptimisticLockingFailureException("Account", nested, batch))));
        when(transferService.get(customer, integrity)).thenThrow(new DataIntegrityViolationException("private",
                new OptimisticLockException("unrelated integrity wrapper", postgresRollback())));
        when(transferService.get(customer, transaction)).thenThrow(new TransactionSystemException("private"));
        when(transferService.get(customer, ambiguous)).thenThrow(new TransactionSystemException("private",
                new IllegalStateException("private", new OptimisticLockException("private"))));
        when(transferService.get(customer, unrelated)).thenThrow(new TransactionSystemException("private",
                new IllegalStateException("unrelated", new SQLException("private", "40001"))));
        var rollbackFailure = new TransactionSystemException("rollback failed",
                new OptimisticLockException("private", postgresRollback()));
        rollbackFailure.initApplicationException(new IllegalStateException("original failure"));
        when(transferService.get(customer, uncertainRollback)).thenThrow(rollbackFailure);
        SQLException conflicting = postgresRollback();
        conflicting.setNextException(new SQLException("connection failed", "08006"));
        when(transferService.get(customer, connectionFailure)).thenThrow(new TransactionSystemException("private",
                new OptimisticLockException("private", conflicting)));
        when(transferService.get(customer, directUnproven)).thenThrow(new OptimisticLockException("private"));
        SQLException first = new SQLException("cycle", postgresRollback());
        SQLException second = new SQLException("cycle");
        first.setNextException(second);
        second.setNextException(first);
        when(transferService.get(customer, cycle)).thenThrow(new TransactionSystemException("private",
                new OptimisticLockException("private", first)));
        when(transferService.get(customer, unconfirmedSql)).thenThrow(new TransactionSystemException("private",
                new OptimisticLockException("private",
                        new PSQLException("no server metadata", PSQLState.SERIALIZATION_FAILURE))));
        for (UUID id : new UUID[] {wrapped, nested, cycle, integrity, transaction, ambiguous, unrelated, uncertainRollback,
                connectionFailure, directUnproven, unconfirmedSql}) {
            mvc.perform(get("/api/v1/transfers/{id}", id).with(user(customer)))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        }

    }

    private PSQLException postgresRollback() {
        return new PSQLException(new ServerErrorMessage("SERROR\0C40001\0Mserialization failure\0\0"));
    }

    @Test
    void frameworkInternalServerErrorUsesStableCode() throws Exception {
        mvc.perform(get("/test-framework-error").with(user(customer)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.detail").value("Internal server error"));
    }

    @Test
    void openApiDescribesBearerSecurityAndCreatedResponses() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/v1/admin/accounts/{accountId}/opening-balance'].post.security[0].bearerAuth").isArray())
                .andExpect(jsonPath("$.paths['/api/v1/admin/accounts/{accountId}/opening-balance'].post.responses['201']").exists())
                .andExpect(jsonPath("$.paths['/api/v1/admin/accounts/{accountId}/opening-balance'].post.description").value("Requires the ADMIN role."))
                .andExpect(jsonPath("$.paths['/api/v1/admin/accounts/{accountId}/opening-balance'].post.responses['409']").exists())
                .andExpect(jsonPath("$.paths['/api/v1/transfers'].post.responses['409'].description").value(
                        org.hamcrest.Matchers.containsString("IDEMPOTENCY_RECORD_EXPIRED")))
                .andExpect(jsonPath("$.paths['/api/v1/transfers/{id}/reverse'].post.responses['403']").exists())
                .andExpect(jsonPath("$.paths['/api/v1/admin/reconciliation'].get.responses['200']").exists())
                .andExpect(jsonPath("$.paths['/api/v1/admin/reconciliation'].get.responses['403']").exists())
                .andExpect(jsonPath("$.paths['/api/v1/transfers'].post.responses['201']").exists());
    }

    @Test
    void conflictAndMaximumPrecisionTransferResponseRetainExistingFields() throws Exception {
        BigDecimal maximum = new BigDecimal("999999999999999.9999");
        TransferResponse body = new TransferResponse(UUID.randomUUID(), "TRF-example", "ACC1", "ACC2", maximum,
                "INR", TransferStatus.SUCCESS, Instant.parse("2026-01-01T00:00:00Z"));
        when(transferService.create(eq(customer), eq("key"), any()))
                .thenReturn(new TransferService.TransferResult(201, body));
        when(transferService.create(eq(customer), eq("conflict"), any()))
                .thenThrow(new ConflictException("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD"));
        String request = """
                {"sourceAccountId":"ACC1","destinationAccountId":"ACC2","amount":999999999999999.9999,"currency":"INR"}
                """;
        String response = mvc.perform(post("/api/v1/transfers").with(user(customer))
                        .header("Idempotency-Key", " key ").contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(body.id().toString()))
                .andExpect(jsonPath("$.referenceId").value("TRF-example"))
                .andExpect(jsonPath("$.sourceAccountId").value("ACC1"))
                .andExpect(jsonPath("$.destinationAccountId").value("ACC2"))
                .andExpect(jsonPath("$.currency").value("INR"))
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.createdAt").value("2026-01-01T00:00:00Z"))
                .andReturn().getResponse().getContentAsString();
        assertTrue(response.contains("999999999999999.9999"));
        assertEquals(body, mapper.readValue(response, TransferResponse.class));
        mvc.perform(post("/api/v1/transfers").with(user(customer)).header("Idempotency-Key", "conflict")
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD"));
    }

    private RequestPostProcessor user(UserPrincipal principal) {
        return authentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    @RestController
    static class InvalidResponseController {
        @GetMapping("/test-invalid-return")
        @Positive
        int invalidReturn() {
            return -1;
        }

        @GetMapping("/test-framework-error")
        void frameworkError() {
            throw new ErrorResponseException(HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }
}
