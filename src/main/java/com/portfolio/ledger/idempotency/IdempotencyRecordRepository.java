package com.portfolio.ledger.idempotency;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, UUID> {
    Optional<IdempotencyRecord> findByUser_IdAndOperationAndIdempotencyKey(
            UUID userId, String operation, String idempotencyKey);

    @Query(value = """
            SELECT r.request_hash AS "requestHash", r.status AS "status",
                   r.response_status_code AS "responseStatusCode",
                   CAST(r.response_body AS text) AS "responseJson",
                   EXTRACT(EPOCH FROM r.expires_at) AS "expiresAtEpoch",
                   t.id AS "transferId", t.reference_id AS "transferReference",
                   EXTRACT(EPOCH FROM t.created_at) AS "transferCreatedAtEpoch",
                   t.source_account_id AS "sourceId", s.account_number AS "sourceNumber",
                   t.destination_account_id AS "destinationId", d.account_number AS "destinationNumber",
                   t.amount AS "transferAmount", t.currency AS "transferCurrency",
                   t.status AS "transferStatus", t.initiated_by AS "initiatedBy",
                   t.reversal_of_transfer_id AS "reversalOfTransferId"
            FROM idempotency_records r
            LEFT JOIN transfers t ON t.id = r.transfer_id
            LEFT JOIN accounts s ON s.id = t.source_account_id
            LEFT JOIN accounts d ON d.id = t.destination_account_id
            WHERE r.user_id = :userId AND r.operation = :operation AND r.idempotency_key = :key
            """, nativeQuery = true)
    Optional<ReplaySnapshot> findReplaySnapshot(
            @Param("userId") UUID userId, @Param("operation") String operation,
            @Param("key") String key);

    interface ReplaySnapshot {
        String getRequestHash();
        String getStatus();
        Integer getResponseStatusCode();
        String getResponseJson();
        BigDecimal getExpiresAtEpoch();
        UUID getTransferId();
        String getTransferReference();
        BigDecimal getTransferCreatedAtEpoch();
        UUID getSourceId();
        String getSourceNumber();
        UUID getDestinationId();
        String getDestinationNumber();
        BigDecimal getTransferAmount();
        String getTransferCurrency();
        String getTransferStatus();
        UUID getInitiatedBy();
        UUID getReversalOfTransferId();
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
