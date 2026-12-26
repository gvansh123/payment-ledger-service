package com.portfolio.ledger.account;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Service
public class AccountReconciliationService {
    @PersistenceContext
    private EntityManager entityManager;

    @Transactional(readOnly = true)
    public List<ReconciliationResult> reconcileAll() {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery("""
                SELECT a.id, a.balance,
                       COALESCE(SUM(CASE WHEN le.entry_type = 'CREDIT' THEN le.amount
                                         WHEN le.entry_type = 'DEBIT' THEN -le.amount
                                         ELSE 0 END), 0) AS ledger_balance
                FROM accounts a
                LEFT JOIN ledger_entries le ON le.account_id = a.id
                GROUP BY a.id, a.balance
                ORDER BY a.id
                """).getResultList();
        return rows.stream().map(row -> {
            BigDecimal accountBalance = (BigDecimal) row[1];
            BigDecimal ledgerBalance = (BigDecimal) row[2];
            return new ReconciliationResult(
                    (UUID) row[0], accountBalance, ledgerBalance, accountBalance.compareTo(ledgerBalance) == 0);
        }).toList();
    }

    public record ReconciliationResult(
            UUID accountId, BigDecimal accountBalance, BigDecimal ledgerBalance, boolean reconciled) {
    }
}
