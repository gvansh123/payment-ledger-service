package com.portfolio.ledger.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.exception.NotFoundException;
import com.portfolio.ledger.user.UserRole;
import com.portfolio.ledger.idempotency.IdempotencyRecord;
import com.portfolio.ledger.idempotency.IdempotencyRecordRepository;
import com.portfolio.ledger.idempotency.IdempotencyStatus;
import com.portfolio.ledger.idempotency.RequestFingerprint;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class TransferService {
    private final TransferTransaction transferTransaction;
    private final IdempotencyRecordRepository idempotencyRepository;
    private final RequestFingerprint fingerprint;
    private final ObjectMapper objectMapper;

    public TransferService(
            TransferTransaction transferTransaction,
            IdempotencyRecordRepository idempotencyRepository,
            RequestFingerprint fingerprint,
            ObjectMapper objectMapper) {
        this.transferTransaction = transferTransaction;
        this.idempotencyRepository = idempotencyRepository;
        this.fingerprint = fingerprint;
        this.objectMapper = objectMapper;
    }

    public TransferResult create(UserPrincipal principal, String key, TransferRequest request) {
        try {
            return transferTransaction.execute(principal, key, request);
        } catch (PessimisticLockingFailureException exception) {
            throw new com.portfolio.ledger.exception.ServiceUnavailableException("TRANSFER_LOCK_UNAVAILABLE");
        } catch (DataIntegrityViolationException exception) {
            IdempotencyRecord existing = idempotencyRepository
                    .findByUser_IdAndOperationAndIdempotencyKey(
                            principal.id(), TransferTransaction.OPERATION, key)
                    .orElseThrow(() -> exception);
            String currentHash = fingerprint.hash(
                    request.sourceAccountId(), request.destinationAccountId(), request.amount(), request.currency());
            if (!existing.getRequestHash().equals(currentHash)) {
                throw new ConflictException("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD");
            }
            if (existing.getStatus() == IdempotencyStatus.IN_PROGRESS) {
                throw new ConflictException("REQUEST_ALREADY_IN_PROGRESS");
            }
            if (existing.getStatus() != IdempotencyStatus.COMPLETED) {
                throw new ConflictException("IDEMPOTENT_REQUEST_FAILED");
            }
            return new TransferResult(existing.getResponseStatusCode(),
                    objectMapper.convertValue(existing.getResponseBody(), TransferResponse.class));
        }
    }

    public TransferResult reverse(UserPrincipal principal, UUID transferId) {
        return transferTransaction.reverse(principal, transferId);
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
