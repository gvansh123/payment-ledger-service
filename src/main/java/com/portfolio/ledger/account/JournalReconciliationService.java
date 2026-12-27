package com.portfolio.ledger.account;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class JournalReconciliationService {
    private final ReconciliationRepository repository;

    public JournalReconciliationService(ReconciliationRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page<ReconciliationRepository.IntegrityIssue> reconcile(Pageable pageable) {
        return repository.findIntegrityIssues(pageable);
    }
}
