package com.portfolio.ledger.account;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class AccountReconciliationService {
    private final ReconciliationRepository repository;

    public AccountReconciliationService(ReconciliationRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ReconciliationResult> reconcileAll() {
        return repository.findAccountSnapshots().stream().map(AccountReconciliationService::reconcile).toList();
    }

    private static ReconciliationResult reconcile(ReconciliationRepository.AccountSnapshot snapshot) {
        boolean matches = snapshot.balanceValid()
                && snapshot.accountBalance().compareTo(snapshot.ledgerBalance()) == 0;
        boolean accountingIntegrity = snapshot.balanceValid()
                && snapshot.currencyConsistent() && snapshot.accountingIssues().isEmpty();
        TreeSet<String> issues = new TreeSet<>(snapshot.accountingIssues());
        if (!snapshot.balanceValid()) {
            issues.add("INVALID_ACCOUNT_BALANCE");
        } else if (!matches) {
            issues.add("BALANCE_MISMATCH");
        }
        if (!snapshot.currencyConsistent()) {
            issues.add("CURRENCY_MISMATCH");
        }
        return new ReconciliationResult(
                snapshot.accountId(), snapshot.accountBalance(), snapshot.ledgerBalance(),
                matches && snapshot.currencyConsistent(),
                snapshot.currencyConsistent(), accountingIntegrity, List.copyOf(issues));
    }

    public record ReconciliationResult(
            UUID accountId, BigDecimal accountBalance, BigDecimal ledgerBalance, boolean reconciled,
            boolean currencyConsistent, boolean accountingIntegrity, List<String> reconciliationIssues) {
    }
}
