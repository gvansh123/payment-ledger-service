package com.portfolio.ledger.transfer;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

public record TransferResponse(
        UUID id,
        String referenceId,
        String sourceAccountId,
        String destinationAccountId,
        BigDecimal amount,
        String currency,
        TransferStatus status,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant createdAt) {
    static TransferResponse from(Transfer transfer) {
        return new TransferResponse(
                transfer.getId(),
                transfer.getReferenceId(),
                transfer.getSourceAccount().getAccountNumber(),
                transfer.getDestinationAccount().getAccountNumber(),
                transfer.getAmount(),
                transfer.getCurrency(),
                transfer.getStatus(),
                transfer.getCreatedAt());
    }

    TransferResponse withCanonicalCreatedAt() {
        // Match PostgreSQL JDBC's microsecond rounding for the newly inserted transfer.
        Instant canonical = createdAt.plusNanos(500).truncatedTo(ChronoUnit.MICROS);
        return new TransferResponse(id, referenceId, sourceAccountId, destinationAccountId,
                amount, currency, status, canonical);
    }
}
