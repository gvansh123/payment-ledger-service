package com.portfolio.ledger.account;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AccountRepository extends JpaRepository<Account, UUID> {
    List<Account> findAllByOwner_IdOrderByCreatedAtDesc(UUID ownerId);

    Optional<Account> findByAccountNumber(String accountNumber);

    Optional<Account> findByIdAndOwner_Id(UUID id, UUID ownerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") UUID id);

    @Query(value = """
            SELECT (balance IS NULL OR balance = CAST('NaN' AS numeric)) AS "invalidBalance",
                   (balance = 0) AS "zeroBalance"
            FROM accounts WHERE id = :id FOR UPDATE
            """, nativeQuery = true)
    Optional<LockedOpeningBalance> findOpeningBalanceForUpdate(@Param("id") UUID id);

    interface LockedOpeningBalance {
        boolean getInvalidBalance();
        boolean getZeroBalance();
    }
}
