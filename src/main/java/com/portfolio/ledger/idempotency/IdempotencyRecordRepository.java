package com.portfolio.ledger.idempotency;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, UUID> {
    Optional<IdempotencyRecord> findByUser_IdAndOperationAndIdempotencyKey(
            UUID userId, String operation, String idempotencyKey);

    @Modifying
    @Query("""
            delete from IdempotencyRecord r
            where r.user.id = :userId
              and r.operation = :operation
              and r.idempotencyKey = :key
              and r.expiresAt <= :now
            """)
    int deleteExpired(
            @Param("userId") UUID userId,
            @Param("operation") String operation,
            @Param("key") String key,
            @Param("now") Instant now);
}
