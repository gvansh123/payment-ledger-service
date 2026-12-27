package com.portfolio.ledger.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.exception.NotFoundException;
import com.portfolio.ledger.exception.PostgresConstraintViolations;
import com.portfolio.ledger.user.UserRole;
import com.portfolio.ledger.idempotency.IdempotencyRecordRepository;
import com.portfolio.ledger.idempotency.IdempotencyStatus;
import com.portfolio.ledger.idempotency.RequestFingerprint;
import com.portfolio.ledger.idempotency.ReplayExpiry;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.Locale;
import java.util.Objects;

@Service
public class TransferService {
    private final TransferTransaction transferTransaction;
    private final IdempotencyRecordRepository idempotencyRepository;
    private final RequestFingerprint fingerprint;
    private final ObjectMapper objectMapper;
    private final ReplayExpiry replayExpiry;

    public TransferService(
            TransferTransaction transferTransaction,
            IdempotencyRecordRepository idempotencyRepository,
            RequestFingerprint fingerprint,
            ObjectMapper objectMapper, ReplayExpiry replayExpiry) {
        this.transferTransaction = transferTransaction;
        this.idempotencyRepository = idempotencyRepository;
        this.fingerprint = fingerprint;
        this.objectMapper = objectMapper;
        this.replayExpiry = replayExpiry;
    }

    public TransferResult create(UserPrincipal principal, String key, TransferRequest request) {
        try {
            return transferTransaction.execute(principal, key, request);
        } catch (PessimisticLockingFailureException exception) {
            throw new com.portfolio.ledger.exception.ServiceUnavailableException("TRANSFER_LOCK_UNAVAILABLE");
        } catch (DataIntegrityViolationException exception) {
            if (!PostgresConstraintViolations.isUniqueConstraint(exception, "uq_idempotency_scope")) {
                throw exception;
            }
            var existing = idempotencyRepository
                    .findReplaySnapshot(principal.id(), TransferTransaction.OPERATION, key)
                    .orElseThrow(() -> exception);
            replayExpiry.requireUnexpired(existing.getExpiresAtEpoch());
            String currentHash = fingerprint.hash(
                    request.sourceAccountId(), request.destinationAccountId(), request.amount(), request.currency());
            if (!existing.getRequestHash().equals(currentHash)) {
                throw new ConflictException("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD");
            }
            if (IdempotencyStatus.IN_PROGRESS.name().equals(existing.getStatus())) {
                throw new ConflictException("REQUEST_ALREADY_IN_PROGRESS");
            }
            if (!IdempotencyStatus.COMPLETED.name().equals(existing.getStatus())) {
                throw new ConflictException("IDEMPOTENT_REQUEST_FAILED");
            }
            if (!Integer.valueOf(201).equals(existing.getResponseStatusCode()) || existing.getResponseJson() == null) {
                throw new IllegalStateException("Completed transfer response is missing");
            }
            try {
                TransferResponse body = objectMapper.readValue(existing.getResponseJson(), TransferResponse.class);
                if (body == null || body.id() == null || body.referenceId() == null
                        || body.referenceId().isBlank() || body.referenceId().length() > 64
                        || body.sourceAccountId() == null || body.sourceAccountId().isBlank()
                        || body.sourceAccountId().length() > 20 || body.destinationAccountId() == null
                        || body.destinationAccountId().isBlank() || body.destinationAccountId().length() > 20
                        || body.sourceAccountId().equals(body.destinationAccountId())
                        || !isValidAmount(body.amount())
                        || body.amount().compareTo(request.amount()) != 0
                        || body.currency() == null || !body.currency().matches("[A-Z]{3}")
                        || !body.currency().equals(request.currency().trim().toUpperCase(Locale.ROOT))
                        || body.status() != TransferStatus.SUCCESS || body.createdAt() == null
                        || !body.id().equals(existing.getTransferId())
                        || !body.referenceId().equals(existing.getTransferReference())
                        || !matchesCreatedAt(body.createdAt(), existing.getTransferCreatedAtEpoch())
                        || !body.sourceAccountId().equals(existing.getSourceNumber())
                        || !body.destinationAccountId().equals(existing.getDestinationNumber())
                        || !matchesAccount(request.sourceAccountId(), existing.getSourceId(), existing.getSourceNumber())
                        || !matchesAccount(request.destinationAccountId(), existing.getDestinationId(),
                                existing.getDestinationNumber())
                        || existing.getTransferAmount() == null
                        || body.amount().compareTo(existing.getTransferAmount()) != 0
                        || !body.currency().equals(existing.getTransferCurrency())
                        || !principal.id().equals(existing.getInitiatedBy())
                        || existing.getReversalOfTransferId() != null
                        || !(TransferStatus.SUCCESS.name().equals(existing.getTransferStatus())
                                || TransferStatus.REVERSED.name().equals(existing.getTransferStatus()))) {
                    throw new IllegalStateException("Completed transfer response is invalid");
                }
                replayExpiry.requireUnexpired(existing.getExpiresAtEpoch());
                return new TransferResult(existing.getResponseStatusCode(), body);
            } catch (JsonProcessingException malformed) {
                throw new IllegalStateException("Could not read the stored transfer response", malformed);
            }

        }
    }

    private boolean matchesAccount(String identifier, UUID id, String number) {
        if (identifier == null || id == null || number == null) {
            return false;
        }
        String value = identifier.trim();
        try {
            return id.equals(UUID.fromString(value));
        } catch (IllegalArgumentException ignored) {
            return Objects.equals(value.toUpperCase(Locale.ROOT), number);
        }
    }

    private boolean matchesCreatedAt(Instant createdAt, BigDecimal persistedEpoch) {
        if (createdAt == null || persistedEpoch == null) {
            return false;
        }
        BigDecimal seconds = BigDecimal.valueOf(createdAt.getEpochSecond());
        long nanos = createdAt.getNano();
        // Historical JSON may retain nanos lost on database write; those digits cannot be authenticated.
        BigDecimal truncated = seconds.add(BigDecimal.valueOf(nanos / 1_000, 6));
        BigDecimal rounded = seconds.add(BigDecimal.valueOf((nanos + 500) / 1_000, 6));
        return persistedEpoch.compareTo(truncated) == 0 || persistedEpoch.compareTo(rounded) == 0;
    }

    public TransferResult reverse(UserPrincipal principal, UUID transferId) {
        return transferTransaction.reverse(principal, transferId);
    }

    private boolean isValidAmount(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0) {
            return false;
        }
        BigDecimal normalized = amount.stripTrailingZeros();
        return normalized.scale() <= 4 && (long) normalized.precision() - normalized.scale() <= 15;
    }

    @Transactional(readOnly = true)
    public TransferResponse get(UserPrincipal principal, UUID transferId) {
        var transfer = transferTransaction.findTransfer(transferId)
                .orElseThrow(() -> new NotFoundException("TRANSFER_NOT_FOUND"));
        boolean isOwner = transfer.getSourceAccount().getOwner().getId().equals(principal.id())
                || transfer.getDestinationAccount().getOwner().getId().equals(principal.id());
        if (principal.role() != UserRole.ADMIN && !isOwner) {
            throw new ForbiddenException("TRANSFER_ACCESS_DENIED");
        }
        return TransferResponse.from(transfer);
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<TransferResponse> list(
            UserPrincipal principal, org.springframework.data.domain.Pageable pageable) {
        return transferTransaction.findVisibleTransfers(principal, pageable).map(TransferResponse::from);
    }

    public record TransferResult(int statusCode, TransferResponse body) {
    }
}
