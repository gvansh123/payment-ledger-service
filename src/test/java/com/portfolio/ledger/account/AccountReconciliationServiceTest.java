package com.portfolio.ledger.account;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountReconciliationServiceTest {
    private final ReconciliationRepository repository = mock(ReconciliationRepository.class);

    @Test
    void distinguishesBalanceComparisonFromAccountingIntegrity() {
        UUID emptyId = UUID.randomUUID();
        UUID mismatchId = UUID.randomUUID();
        UUID corruptId = UUID.randomUUID();
        UUID validId = UUID.randomUUID();
        UUID invalidBalanceId = UUID.randomUUID();
        when(repository.findAccountSnapshots()).thenReturn(List.of(
                new ReconciliationRepository.AccountSnapshot(
                        emptyId, BigDecimal.ZERO, true, BigDecimal.ZERO, true, List.of()),
                new ReconciliationRepository.AccountSnapshot(
                        mismatchId, BigDecimal.TEN, true, BigDecimal.ONE, true, List.of()),
                new ReconciliationRepository.AccountSnapshot(
                        corruptId, BigDecimal.TEN, true, BigDecimal.TEN, false, List.of("INVALID_REVERSAL")),
                new ReconciliationRepository.AccountSnapshot(
                        validId, BigDecimal.TEN, true, BigDecimal.TEN, true, List.of()),
                new ReconciliationRepository.AccountSnapshot(
                        invalidBalanceId, null, false, BigDecimal.ZERO, true, List.of())));

        var results = new AccountReconciliationService(repository).reconcileAll();

        assertTrue(results.get(0).reconciled());
        assertTrue(results.get(0).accountingIntegrity());
        assertTrue(results.get(0).reconciliationIssues().isEmpty());
        assertFalse(results.get(1).reconciled());
        assertTrue(results.get(1).accountingIntegrity());
        assertEquals(List.of("BALANCE_MISMATCH"), results.get(1).reconciliationIssues());
        assertFalse(results.get(2).reconciled());
        assertFalse(results.get(2).currencyConsistent());
        assertFalse(results.get(2).accountingIntegrity());
        assertEquals(List.of("CURRENCY_MISMATCH", "INVALID_REVERSAL"), results.get(2).reconciliationIssues());
        assertTrue(results.get(3).reconciled());
        assertTrue(results.get(3).accountingIntegrity());
        assertEquals(invalidBalanceId, results.get(4).accountId());
        assertNull(results.get(4).accountBalance());
        assertFalse(results.get(4).reconciled());
        assertFalse(results.get(4).accountingIntegrity());
        assertEquals(List.of("INVALID_ACCOUNT_BALANCE"), results.get(4).reconciliationIssues());
    }

    @Test
    void preservesIssuePageFromRepository() {
        var pageable = PageRequest.of(1, 1);
        var issue = new ReconciliationRepository.IntegrityIssue(
                "JOURNAL", UUID.randomUUID(), "TRANSFER", "INR", 2L,
                BigDecimal.TEN, BigDecimal.ONE, List.of(), List.of("UNBALANCED"));
        when(repository.findIntegrityIssues(pageable)).thenReturn(new PageImpl<>(List.of(issue), pageable, 2));

        var page = new JournalReconciliationService(repository).reconcile(pageable);

        assertEquals(2, page.getTotalElements());
        assertEquals(List.of(issue), page.getContent());
        verify(repository).findIntegrityIssues(pageable);
    }
}
