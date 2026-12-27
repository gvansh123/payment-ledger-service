package com.portfolio.ledger.ledger;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface JournalTransactionRepository extends JpaRepository<JournalTransaction, UUID> {
    Optional<JournalTransaction> findByReferenceId(String referenceId);

    boolean existsByOpeningBalanceAccount_Id(UUID accountId);
}
