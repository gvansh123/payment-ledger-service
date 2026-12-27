package com.portfolio.ledger.account;

import com.portfolio.ledger.auth.JwtAuthenticationFilter;
import com.portfolio.ledger.auth.JwtService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.config.SecurityConfig;
import com.portfolio.ledger.ledger.JournalTransactionType;
import com.portfolio.ledger.ledger.LedgerEntryType;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({AccountController.class, ReconciliationController.class})
@Import({SecurityConfig.class, JwtAuthenticationFilter.class})
class AccountReconciliationControllerTest {
    @Autowired
    MockMvc mvc;
    @MockitoBean
    AccountService accountService;
    @MockitoBean
    AccountReconciliationService accountReconciliationService;
    @MockitoBean
    JournalReconciliationService journalReconciliationService;
    @MockitoBean
    JwtService jwtService;
    @MockitoBean
    UserRepository userRepository;

    @Test
    void statementReturnsJournalFieldsAndNullableTransfer() throws Exception {
        UUID accountId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();
        var principal = new UserPrincipal(UUID.randomUUID(), "owner@example.test", "hash", UserRole.CUSTOMER);
        var entry = new AccountService.StatementEntry(
                UUID.randomUUID(), null, LedgerEntryType.CREDIT, BigDecimal.TEN, "INR", Instant.EPOCH,
                journalId, JournalTransactionType.OPENING_BALANCE, "opening-reference", accountId);
        when(accountService.statement(eq(principal), eq(accountId.toString()), any()))
                .thenReturn(new PageImpl<>(List.of(entry), PageRequest.of(0, 1), 1));

        mvc.perform(get("/api/v1/accounts/{id}/statement", accountId).param("size", "1")
                        .with(authentication(new UsernamePasswordAuthenticationToken(
                                principal, null, principal.getAuthorities()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].transferId").isEmpty())
                .andExpect(jsonPath("$.content[0].journalTransactionId").value(journalId.toString()))
                .andExpect(jsonPath("$.content[0].journalTransactionType").value("OPENING_BALANCE"))
                .andExpect(jsonPath("$.content[0].journalReference").value("opening-reference"))
                .andExpect(jsonPath("$.content[0].customerAccountId").value(accountId.toString()))
                .andExpect(jsonPath("$.content[0].journalDescription").doesNotExist());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void adminCanAccessBothReconciliationEndpointsAndPaginationIsBounded() throws Exception {
        UUID accountId = UUID.randomUUID();
        var result = new AccountReconciliationService.ReconciliationResult(
                accountId, BigDecimal.TEN, BigDecimal.TEN, false, false, false, List.of("CURRENCY_MISMATCH"));
        var invalidBalance = new AccountReconciliationService.ReconciliationResult(
                UUID.randomUUID(), null, BigDecimal.ZERO, false, true, false, List.of("INVALID_ACCOUNT_BALANCE"));
        var issue = new ReconciliationRepository.IntegrityIssue(
                "JOURNAL", UUID.randomUUID(), "TRANSFER", "INR", 2L,
                BigDecimal.TEN, BigDecimal.ONE, List.of(accountId), List.of("UNBALANCED"));
        when(accountReconciliationService.reconcileAll()).thenReturn(List.of(result, invalidBalance));
        when(journalReconciliationService.reconcile(PageRequest.of(1, 2)))
                .thenReturn(new PageImpl<>(List.of(issue), PageRequest.of(1, 2), 3));

        mvc.perform(get("/api/v1/admin/reconciliation"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].accountId").value(accountId.toString()))
                .andExpect(jsonPath("$[0].reconciled").value(false))
                .andExpect(jsonPath("$[0].currencyConsistent").value(false))
                .andExpect(jsonPath("$[0].accountingIntegrity").value(false))
                .andExpect(jsonPath("$[0].reconciliationIssues[0]").value("CURRENCY_MISMATCH"))
                .andExpect(jsonPath("$[1].accountBalance").isEmpty())
                .andExpect(jsonPath("$[1].reconciled").value(false))
                .andExpect(jsonPath("$[1].accountingIntegrity").value(false))
                .andExpect(jsonPath("$[1].reconciliationIssues[0]").value("INVALID_ACCOUNT_BALANCE"));
        mvc.perform(get("/api/v1/admin/reconciliation/journals").param("page", "1").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.content[0].issues[0]").value("UNBALANCED"));
        mvc.perform(get("/api/v1/admin/reconciliation/journals").param("size", "101"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/admin/reconciliation/journals").param("size", "0"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/admin/reconciliation/journals").param("page", "-1"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void customerCannotAccessEitherReconciliationEndpoint() throws Exception {
        mvc.perform(get("/api/v1/admin/reconciliation")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/reconciliation/journals")).andExpect(status().isForbidden());
        verify(accountReconciliationService, never()).reconcileAll();
        verify(journalReconciliationService, never()).reconcile(any());
    }

    @Test
    void anonymousRequestsCannotAccessReconciliation() throws Exception {
        mvc.perform(get("/api/v1/admin/reconciliation")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/admin/reconciliation/journals")).andExpect(status().isUnauthorized());
    }
}
