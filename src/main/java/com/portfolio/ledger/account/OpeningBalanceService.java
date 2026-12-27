package com.portfolio.ledger.account;

import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.BadRequestException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.exception.ServiceUnavailableException;
import com.portfolio.ledger.idempotency.RequestFingerprint;
import com.portfolio.ledger.user.UserRole;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.UUID;

@Service
public class OpeningBalanceService {
    private final OpeningBalanceTransaction transaction;
    private final RequestFingerprint fingerprint;
    private final ThreadLocal<UUID> workerActor = new ThreadLocal<>();

    public OpeningBalanceService(OpeningBalanceTransaction transaction, RequestFingerprint fingerprint) {
        this.transaction = transaction;
        this.fingerprint = fingerprint;
    }

    @PreAuthorize("hasRole('ADMIN')")
    @Transactional(propagation = Propagation.NEVER)
    public OpeningBalanceResult open(UserPrincipal principal, UUID accountId, String key, BigDecimal amount) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (principal == null || principal.id() == null || principal.role() != UserRole.ADMIN
                || authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof UserPrincipal authenticated)
                || !principal.id().equals(authenticated.id()) || authenticated.role() != UserRole.ADMIN) {
            throw new ForbiddenException("ADMIN_REQUIRED");
        }
        if (accountId == null || key == null || key.length() > 255 || key.isBlank()) {
            throw new BadRequestException("INVALID_OPENING_BALANCE_REQUEST");
        }
        BigDecimal normalizedAmount = validateAmount(amount);
        String normalizedKey = key.trim();
        String requestHash = fingerprint.hashOpeningBalance(accountId, normalizedAmount);
        workerActor.set(principal.id());
        try {
            return transaction.execute(principal.id(), accountId, normalizedKey, normalizedAmount, requestHash);
        } catch (OpeningBalanceTransaction.ReservationConflict exception) {
            return transaction.replay(principal.id(), accountId, normalizedKey, normalizedAmount, requestHash);
        } catch (PessimisticLockingFailureException exception) {
            throw new ServiceUnavailableException("OPENING_BALANCE_LOCK_UNAVAILABLE");
        } finally {
            workerActor.remove();
        }
    }

    public boolean isWorkerInvocationAuthorized(UUID actorId) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return actorId != null && actorId.equals(workerActor.get())
                && !TransactionSynchronizationManager.isActualTransactionActive()
                && authentication != null && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof UserPrincipal principal
                && actorId.equals(principal.id()) && principal.role() == UserRole.ADMIN;
    }

    static BigDecimal validateAmount(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.scale() > 4
                || (long) amount.precision() - amount.scale() > 15) {
            throw new BadRequestException("INVALID_OPENING_BALANCE_AMOUNT");
        }
        return amount.setScale(4, RoundingMode.UNNECESSARY);
    }

    public record OpeningBalanceResponse(
            UUID accountId, UUID journalTransactionId, BigDecimal amount, String currency, BigDecimal balance) {
        public OpeningBalanceResponse {
            Objects.requireNonNull(accountId, "accountId is required");
            Objects.requireNonNull(journalTransactionId, "journalTransactionId is required");
            if (currency == null || !currency.matches("[A-Z]{3}")) {
                throw new IllegalArgumentException("Invalid opening-balance currency");
            }
            Objects.requireNonNull(amount, "amount is required");
            Objects.requireNonNull(balance, "balance is required");
            amount = amount.setScale(4, RoundingMode.UNNECESSARY);
            balance = balance.setScale(4, RoundingMode.UNNECESSARY);
            if (amount.signum() <= 0 || amount.precision() > 19 || balance.compareTo(amount) != 0) {
                throw new IllegalArgumentException("Invalid opening-balance amounts");
            }
        }
    }

    public record OpeningBalanceResult(int statusCode, OpeningBalanceResponse body) {
    }
}
