package com.portfolio.ledger.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ledger.account.Account;
import com.portfolio.ledger.account.AccountRepository;
import com.portfolio.ledger.audit.AuditService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.exception.NotFoundException;
import com.portfolio.ledger.idempotency.IdempotencyRecord;
import com.portfolio.ledger.idempotency.IdempotencyRecordRepository;
import com.portfolio.ledger.idempotency.RequestFingerprint;
import com.portfolio.ledger.ledger.LedgerEntry;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.ledger.LedgerEntryType;
import com.portfolio.ledger.ledger.JournalPostingService;
import com.portfolio.ledger.ledger.JournalTransaction;
import com.portfolio.ledger.ledger.JournalTransactionRepository;
import com.portfolio.ledger.ledger.JournalTransactionType;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class TransferTransaction {
    static final String OPERATION = "CREATE_TRANSFER";

    private final AccountRepository accountRepository;
    private final UserRepository userRepository;
    private final TransferRepository transferRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final JournalTransactionRepository journalTransactionRepository;
    private final JournalPostingService journalPostingService;
    private final IdempotencyRecordRepository idempotencyRepository;
    private final RequestFingerprint fingerprint;
    private final ObjectMapper objectMapper;
    private final AuditService auditService;

    public TransferTransaction(
            AccountRepository accountRepository,
            UserRepository userRepository,
            TransferRepository transferRepository,
            LedgerEntryRepository ledgerEntryRepository,
            JournalTransactionRepository journalTransactionRepository,
            JournalPostingService journalPostingService,
            IdempotencyRecordRepository idempotencyRepository,
            RequestFingerprint fingerprint,
            ObjectMapper objectMapper,
            AuditService auditService) {
        this.accountRepository = accountRepository;
        this.userRepository = userRepository;
        this.transferRepository = transferRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.journalTransactionRepository = journalTransactionRepository;
        this.journalPostingService = journalPostingService;
        this.idempotencyRepository = idempotencyRepository;
        this.fingerprint = fingerprint;
        this.objectMapper = objectMapper;
        this.auditService = auditService;
    }

    @Transactional
    public TransferService.TransferResult execute(UserPrincipal principal, String key, TransferRequest request) {
        idempotencyRepository.deleteExpired(principal.id(), OPERATION, key, Instant.now());
        String requestHash = fingerprint.hash(
                request.sourceAccountId(), request.destinationAccountId(), request.amount(), request.currency());
        User user = userRepository.findById(principal.id())
                .orElseThrow(() -> new NotFoundException("USER_NOT_FOUND"));
        IdempotencyRecord idempotency = idempotencyRepository.saveAndFlush(new IdempotencyRecord(
                user, OPERATION, key, requestHash, Instant.now().plus(30, ChronoUnit.DAYS)));

        UUID sourceId = resolveAccountId(request.sourceAccountId());
        UUID destinationId = resolveAccountId(request.destinationAccountId());
        if (sourceId.equals(destinationId)) {
            throw new ConflictException("SAME_ACCOUNT_TRANSFER_NOT_ALLOWED");
        }

        List<UUID> lockOrder = List.of(sourceId, destinationId).stream().sorted().toList();
        Account first = accountRepository.findByIdForUpdate(lockOrder.get(0))
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND"));
        Account second = accountRepository.findByIdForUpdate(lockOrder.get(1))
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND"));
        Account source = first.getId().equals(sourceId) ? first : second;
        Account destination = first.getId().equals(destinationId) ? first : second;

        if (!source.getOwner().getId().equals(principal.id())) {
            throw new ForbiddenException("SOURCE_ACCOUNT_ACCESS_DENIED");
        }
        String currency = request.currency().trim().toUpperCase(Locale.ROOT);
        if (!source.getCurrency().equals(currency) || !destination.getCurrency().equals(currency)) {
            throw new ConflictException("CURRENCY_MISMATCH");
        }

        source.debit(request.amount());
        destination.credit(request.amount());
        String transferReference = "TRF-" + UUID.randomUUID();
        JournalTransaction journal = journalTransactionRepository.saveAndFlush(new JournalTransaction(
                "TRANSFER-" + transferReference, JournalTransactionType.TRANSFER,
                "Transfer " + transferReference, currency, user, null));
        Transfer transfer = transferRepository.saveAndFlush(new Transfer(
                transferReference, source, destination, request.amount(), currency, user, journal));
        List<LedgerEntry> entries = List.of(
                new LedgerEntry(journal, transfer, source, null, LedgerEntryType.DEBIT, request.amount(), currency),
                new LedgerEntry(journal, transfer, destination, null, LedgerEntryType.CREDIT, request.amount(), currency));
        journalPostingService.validate(journal, entries);
        ledgerEntryRepository.saveAll(entries);

        TransferResponse response = TransferResponse.from(transfer).withCanonicalCreatedAt();
        idempotency.complete(201, objectMapper.valueToTree(response), transfer);
        idempotencyRepository.save(idempotency);
        auditService.record(user, "TRANSFER_CREATED", "TRANSFER", transfer.getId().toString(),
                java.util.Map.of("referenceId", transfer.getReferenceId(), "amount", transfer.getAmount(),
                        "currency", currency));
        return new TransferService.TransferResult(201, response);
    }

    @Transactional
    public TransferService.TransferResult reverse(UserPrincipal principal, UUID transferId) {
        Transfer original = transferRepository.findByIdForUpdate(transferId)
                .orElseThrow(() -> new NotFoundException("TRANSFER_NOT_FOUND"));
        if (original.getStatus() != TransferStatus.SUCCESS) {
            throw new ConflictException("TRANSFER_NOT_REVERSIBLE");
        }

        UUID sourceId = original.getDestinationAccount().getId();
        UUID destinationId = original.getSourceAccount().getId();
        List<UUID> lockOrder = List.of(sourceId, destinationId).stream().sorted().toList();
        Account first = accountRepository.findByIdForUpdate(lockOrder.get(0))
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND"));
        Account second = accountRepository.findByIdForUpdate(lockOrder.get(1))
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND"));
        Account source = first.getId().equals(sourceId) ? first : second;
        Account destination = first.getId().equals(destinationId) ? first : second;
        User actor = userRepository.findById(principal.id())
                .orElseThrow(() -> new NotFoundException("USER_NOT_FOUND"));

        source.debit(original.getAmount());
        destination.credit(original.getAmount());
        String reversalReference = "TRF-" + UUID.randomUUID();
        JournalTransaction journal = journalTransactionRepository.saveAndFlush(new JournalTransaction(
                "REVERSAL-" + reversalReference, JournalTransactionType.REVERSAL,
                "Reversal " + reversalReference, original.getCurrency(), actor, null));
        Transfer reversal = new Transfer(
                reversalReference, source, destination, original.getAmount(), original.getCurrency(), actor, journal);
        reversal.setReversalOfTransfer(original);
        reversal = transferRepository.saveAndFlush(reversal);
        original.markReversed();
        List<LedgerEntry> entries = List.of(
                new LedgerEntry(journal, reversal, source, null, LedgerEntryType.DEBIT,
                        original.getAmount(), original.getCurrency()),
                new LedgerEntry(journal, reversal, destination, null, LedgerEntryType.CREDIT,
                        original.getAmount(), original.getCurrency()));
        journalPostingService.validate(journal, entries);
        ledgerEntryRepository.saveAll(entries);
        auditService.record(actor, "TRANSFER_REVERSED", "TRANSFER", original.getId().toString(),
                java.util.Map.of("reversalTransferId", reversal.getId().toString(),
                        "amount", original.getAmount(), "currency", original.getCurrency()));
        return new TransferService.TransferResult(201, TransferResponse.from(reversal).withCanonicalCreatedAt());
    }

    @Transactional(readOnly = true)
    public java.util.Optional<Transfer> findTransfer(UUID transferId) {
        return transferRepository.findById(transferId);
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<Transfer> findVisibleTransfers(
            UserPrincipal principal, org.springframework.data.domain.Pageable pageable) {
        return transferRepository.findVisibleToUser(
                principal.id(), principal.role() == com.portfolio.ledger.user.UserRole.ADMIN, pageable);
    }

    private UUID resolveAccountId(String identifier) {
        String trimmed = identifier.trim();
        UUID id = parseUuid(trimmed);
        if (id != null) {
            return accountRepository.findById(id)
                    .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND")).getId();
        }
        return accountRepository.findByAccountNumber(trimmed.toUpperCase(Locale.ROOT))
                .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND")).getId();
    }

    private UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
