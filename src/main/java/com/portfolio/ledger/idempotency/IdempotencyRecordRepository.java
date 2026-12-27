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

    @Query(value = """
            SELECT request_hash AS "requestHash", status AS "status",
                   response_status_code AS "responseStatusCode",
                   CAST(response_body AS text) AS "responseJson",
                   (expires_at > :now) AS "unexpired"
            FROM idempotency_records
            WHERE user_id = :userId AND operation = :operation AND idempotency_key = :key
            """, nativeQuery = true)
    Optional<ReplaySnapshot> findReplaySnapshot(
            @Param("userId") UUID userId, @Param("operation") String operation,
            @Param("key") String key, @Param("now") Instant now);

    interface ReplaySnapshot {
        String getRequestHash();
        String getStatus();
        Integer getResponseStatusCode();
        String getResponseJson();
        boolean getUnexpired();
    }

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
