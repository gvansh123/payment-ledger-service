package com.portfolio.ledger.ledger;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GeneralLedgerAccountRepository extends JpaRepository<GeneralLedgerAccount, UUID> {
    Optional<GeneralLedgerAccount> findByAccountCode(String accountCode);

    Optional<GeneralLedgerAccount> findByAccountCodeAndCurrency(String accountCode, String currency);

    List<GeneralLedgerAccount> findAllByCurrencyAndActiveTrue(String currency);
}
