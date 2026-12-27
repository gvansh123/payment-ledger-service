package com.portfolio.ledger.ledger;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GeneralLedgerAccountRepository extends JpaRepository<GeneralLedgerAccount, UUID> {
    Optional<GeneralLedgerAccount> findByAccountCode(String accountCode);

    Optional<GeneralLedgerAccount> findByAccountCodeAndCurrency(String accountCode, String currency);

    List<GeneralLedgerAccount> findAllByCurrencyAndActiveTrue(String currency);

    @Modifying
    @Query(value = """
            INSERT INTO general_ledger_accounts (account_code, name, account_type, currency, active)
            VALUES (:code, :name, 'EQUITY', :currency, TRUE)
            ON CONFLICT (account_code) DO NOTHING
            """, nativeQuery = true)
    int insertOpeningEquityIfAbsent(
            @Param("code") String code, @Param("name") String name, @Param("currency") String currency);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select g from GeneralLedgerAccount g where g.accountCode = :code")
    Optional<GeneralLedgerAccount> findByAccountCodeForUpdate(@Param("code") String code);
}
