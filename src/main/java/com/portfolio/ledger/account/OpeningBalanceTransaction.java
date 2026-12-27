package com.portfolio.ledger.account;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ledger.audit.AuditService;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.exception.NotFoundException;
import com.portfolio.ledger.exception.PostgresConstraintViolations;
import com.portfolio.ledger.idempotency.IdempotencyRecord;
import com.portfolio.ledger.idempotency.IdempotencyRecordRepository;
import com.portfolio.ledger.idempotency.IdempotencyStatus;
import com.portfolio.ledger.idempotency.ReplayExpiry;
import com.portfolio.ledger.ledger.GeneralLedgerAccount;
import com.portfolio.ledger.ledger.GeneralLedgerAccountRepository;
import com.portfolio.ledger.ledger.GeneralLedgerAccountType;
import com.portfolio.ledger.ledger.JournalPostingService;
import com.portfolio.ledger.ledger.JournalTransaction;
import com.portfolio.ledger.ledger.JournalTransactionRepository;
import com.portfolio.ledger.ledger.JournalTransactionType;
import com.portfolio.ledger.ledger.LedgerEntry;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.ledger.LedgerEntryType;
import com.portfolio.ledger.transfer.TransferRepository;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class OpeningBalanceTransaction {
    private static final String OPERATION = "CREATE_OPENING_BALANCE";
    private final UserRepository users;
    private final AccountRepository accounts;
    private final GeneralLedgerAccountRepository generalLedgerAccounts;
    private final JournalTransactionRepository journals;
    private final LedgerEntryRepository entries;
    private final TransferRepository transfers;
    private final JournalPostingService postingService;
    private final IdempotencyRecordRepository idempotencyRecords;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final ReplayExpiry replayExpiry;

    public OpeningBalanceTransaction(
            UserRepository users, AccountRepository accounts, GeneralLedgerAccountRepository generalLedgerAccounts,
            JournalTransactionRepository journals, LedgerEntryRepository entries, TransferRepository transfers,
            JournalPostingService postingService, IdempotencyRecordRepository idempotencyRecords,
            AuditService auditService, ObjectMapper objectMapper, ReplayExpiry replayExpiry) {
        this.users = users;
        this.accounts = accounts;
        this.generalLedgerAccounts = generalLedgerAccounts;
        this.journals = journals;
        this.entries = entries;
        this.transfers = transfers;
        this.postingService = postingService;
        this.idempotencyRecords = idempotencyRecords;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.replayExpiry = replayExpiry;
    }

    @PreAuthorize("hasRole('ADMIN') and @openingBalanceService.isWorkerInvocationAuthorized(#actorId)")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public OpeningBalanceService.OpeningBalanceResult execute(
            UUID actorId, UUID accountId, String key, BigDecimal amount, String requestHash) {
        BigDecimal normalizedAmount = OpeningBalanceService.validateAmount(amount);
        User actor = requireAdmin(actorId);
        Instant now = Instant.now();
        idempotencyRecords.deleteExpired(actorId, OPERATION, key, now);
        IdempotencyRecord reservation;
        try {
            reservation = idempotencyRecords.saveAndFlush(new IdempotencyRecord(
                    actor, OPERATION, key, requestHash, now.plus(30, ChronoUnit.DAYS)));
        } catch (DataIntegrityViolationException exception) {
            if (PostgresConstraintViolations.isUniqueConstraint(exception, "uq_idempotency_scope")) {
                throw new ReservationConflict(exception);
            }
            throw exception;
        }

        var locked = accounts.findOpeningBalanceForUpdate(accountId)
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND"));
        if (locked.getInvalidBalance()) {
            throw new ConflictException("INVALID_ACCOUNT_BALANCE");
        }
        if (!locked.getZeroBalance()) {
            throw new ConflictException("ACCOUNT_ALREADY_HAS_BALANCE");
        }
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND"));
        if (account.getStatus() != AccountStatus.ACTIVE) {
            throw new ConflictException("ACCOUNT_NOT_ACTIVE");
        }
        if (journals.existsByOpeningBalanceAccount_Id(accountId)
                || entries.existsByAccountId(accountId)
                || transfers.existsBySourceAccount_IdOrDestinationAccount_Id(accountId, accountId)) {
            throw new ConflictException("ACCOUNT_HAS_FINANCIAL_HISTORY");
        }
        String currency = account.getCurrency();
        if (currency == null || !currency.matches("[A-Z]{3}")) {
            throw new ConflictException("INVALID_ACCOUNT_CURRENCY");
        }

        String code = "OPENING_BALANCE_EQUITY_" + currency;
        generalLedgerAccounts.insertOpeningEquityIfAbsent(code, "Opening Balance Equity (" + currency + ")", currency);
        GeneralLedgerAccount equity = generalLedgerAccounts.findByAccountCodeForUpdate(code)
                .orElseThrow(() -> new ConflictException("OPENING_EQUITY_ACCOUNT_UNAVAILABLE"));
        if (!equity.isActive() || equity.getAccountType() != GeneralLedgerAccountType.EQUITY
                || !currency.equals(equity.getCurrency())) {
            throw new ConflictException("INVALID_OPENING_EQUITY_ACCOUNT");
        }

        JournalTransaction journal = journals.saveAndFlush(new JournalTransaction(
                "OPENING-BALANCE-" + accountId, JournalTransactionType.OPENING_BALANCE,
                "Opening balance for customer account " + accountId, currency, actor, account));
        List<LedgerEntry> openingEntries = List.of(
                new LedgerEntry(journal, null, null, equity, LedgerEntryType.DEBIT, normalizedAmount, currency),
                new LedgerEntry(journal, null, account, null, LedgerEntryType.CREDIT, normalizedAmount, currency));
        postingService.validate(journal, openingEntries);
        entries.saveAll(openingEntries);
        account.credit(normalizedAmount);
        var body = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, journal.getId(), normalizedAmount, currency, account.getBalance());
        auditService.record(actor, "OPENING_BALANCE_POSTED", "ACCOUNT", accountId.toString(),
                Map.of("journalTransactionId", journal.getId(), "generalLedgerAccountId", equity.getId(),
                        "amount", normalizedAmount, "currency", currency));
        reservation.complete(201, objectMapper.valueToTree(body), null);
        idempotencyRecords.save(reservation);
        return new OpeningBalanceService.OpeningBalanceResult(201, body);
    }

    @PreAuthorize("hasRole('ADMIN') and @openingBalanceService.isWorkerInvocationAuthorized(#actorId)")
    @Transactional(readOnly = true)
    public OpeningBalanceService.OpeningBalanceResult replay(
            UUID actorId, UUID accountId, String key, BigDecimal amount, String requestHash) {
        requireAdmin(actorId);
        var record = idempotencyRecords.findReplaySnapshot(actorId, OPERATION, key)
                .orElseThrow(() -> new ConflictException("IDEMPOTENCY_RECORD_UNAVAILABLE"));
        replayExpiry.requireUnexpired(record.getExpiresAtEpoch());
        if (!record.getRequestHash().equals(requestHash)) {
            throw new ConflictException("IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD");
        }
        if (IdempotencyStatus.IN_PROGRESS.name().equals(record.getStatus())) {
            throw new ConflictException("REQUEST_ALREADY_IN_PROGRESS");
        }
        if (!IdempotencyStatus.COMPLETED.name().equals(record.getStatus())) {
            throw new ConflictException("IDEMPOTENT_REQUEST_FAILED");
        }
        if (!Integer.valueOf(201).equals(record.getResponseStatusCode()) || record.getResponseJson() == null) {
            throw new IllegalStateException("Completed opening-balance response is missing");
        }
        try {
            var body = objectMapper.readValue(
                    record.getResponseJson(), OpeningBalanceService.OpeningBalanceResponse.class);
            if (body == null || !accountId.equals(body.accountId()) || body.amount().compareTo(amount) != 0) {
                throw new IllegalStateException("Completed opening-balance response is invalid");
            }
            var account = accounts.findById(accountId)
                    .orElseThrow(() -> new IllegalStateException("Opening-balance account is missing"));
            var journal = journals.findById(body.journalTransactionId())
                    .orElseThrow(() -> new IllegalStateException("Opening-balance journal is missing"));
            if (!body.currency().equals(account.getCurrency())
                    || journal.getTransactionType() != JournalTransactionType.OPENING_BALANCE
                    || journal.getOpeningBalanceAccount() == null
                    || !accountId.equals(journal.getOpeningBalanceAccount().getId())
                    || journal.getActor() == null || !actorId.equals(journal.getActor().getId())
                    || !body.currency().equals(journal.getCurrency())
                    || !("OPENING-BALANCE-" + accountId).equals(journal.getReferenceId())
                    || entries.findAllByJournalTransaction_IdOrderByCreatedAtAsc(journal.getId()).stream()
                            .noneMatch(entry -> entry.getEntryType() == LedgerEntryType.CREDIT
                                    && entry.getAccount() != null && accountId.equals(entry.getAccount().getId())
                                    && body.currency().equals(entry.getCurrency())
                                    && entry.getAmount().compareTo(body.amount()) == 0)) {
                throw new IllegalStateException("Completed opening-balance response does not match its journal");
            }
            replayExpiry.requireUnexpired(record.getExpiresAtEpoch());
            return new OpeningBalanceService.OpeningBalanceResult(record.getResponseStatusCode(), body);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not read the stored opening-balance response", exception);
        }
    }

    private User requireAdmin(UUID actorId) {
        User actor = users.findById(actorId).orElseThrow(() -> new ForbiddenException("ADMIN_REQUIRED"));
        if (actor.getRole() != UserRole.ADMIN) {
            throw new ForbiddenException("ADMIN_REQUIRED");
        }
        return actor;
    }

    static final class ReservationConflict extends RuntimeException {
        ReservationConflict(DataIntegrityViolationException cause) {
            super(cause);
        }
    }
}
