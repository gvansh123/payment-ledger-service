package com.portfolio.ledger.transfer;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import jakarta.persistence.LockModeType;

import java.util.Optional;
import java.util.UUID;

public interface TransferRepository extends JpaRepository<Transfer, UUID> {
    Optional<Transfer> findByIdAndInitiatedBy_Id(UUID id, UUID userId);

    Optional<Transfer> findByReferenceId(String referenceId);

    boolean existsBySourceAccount_IdOrDestinationAccount_Id(UUID sourceId, UUID destinationId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Transfer t where t.id = :id")
    Optional<Transfer> findByIdForUpdate(@Param("id") UUID id);

    @Query("""
            select t from Transfer t
            where :admin = true or t.sourceAccount.owner.id = :userId or t.destinationAccount.owner.id = :userId
            order by t.createdAt desc, t.id desc
            """)
    Page<Transfer> findVisibleToUser(
            @Param("userId") UUID userId, @Param("admin") boolean admin, Pageable pageable);
}
