package com.portfolio.ledger.account;

import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.audit.AuditService;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.exception.NotFoundException;
import com.portfolio.ledger.ledger.LedgerEntry;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.user.UserRole;
import com.portfolio.ledger.user.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class AccountService {
    private final AccountRepository accountRepository;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final LedgerEntryRepository ledgerEntryRepository;

    public AccountService(
            AccountRepository accountRepository, UserRepository userRepository, AuditService auditService,
            LedgerEntryRepository ledgerEntryRepository) {
        this.accountRepository = accountRepository;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.ledgerEntryRepository = ledgerEntryRepository;
    }

    @Transactional
    public AccountResponse create(UserPrincipal principal, CreateAccountRequest request) {
        var owner = userRepository.findById(principal.id())
                .orElseThrow(() -> new NotFoundException("USER_NOT_FOUND"));
        String accountNumber = "ACC" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 12).toUpperCase(Locale.ROOT);
        Account account = accountRepository.save(new Account(
                accountNumber, owner, request.currency().toUpperCase(Locale.ROOT)));
        auditService.record(owner, "ACCOUNT_CREATED", "ACCOUNT", account.getId().toString(),
                java.util.Map.of("accountNumber", accountNumber, "currency", account.getCurrency()));
        return AccountResponse.from(account);
    }

    @Transactional(readOnly = true)
    public List<AccountResponse> list(UserPrincipal principal) {
        List<Account> accounts = principal.role() == UserRole.ADMIN
                ? accountRepository.findAll()
                : accountRepository.findAllByOwner_IdOrderByCreatedAtDesc(principal.id());
        return accounts.stream().map(AccountResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public AccountResponse get(UserPrincipal principal, String accountIdentifier) {
        Account account = findAccount(principal, accountIdentifier);
        if (principal.role() != UserRole.ADMIN && !account.getOwner().getId().equals(principal.id())) {
            throw new ForbiddenException("ACCOUNT_ACCESS_DENIED");
        }
        return AccountResponse.from(account);
    }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<StatementEntry> statement(
            UserPrincipal principal, String accountIdentifier, org.springframework.data.domain.Pageable pageable) {
        Account account = findAccount(principal, accountIdentifier);
        return ledgerEntryRepository.findPageByAccountId(account.getId(), pageable).map(StatementEntry::from);
    }

    private Account findAccount(UserPrincipal principal, String identifier) {
        UUID accountId = parseUuid(identifier);
        Account account = accountId == null
                ? accountRepository.findByAccountNumber(identifier.toUpperCase(Locale.ROOT))
                    .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND"))
                : accountRepository.findById(accountId)
                    .orElseThrow(() -> new NotFoundException("ACCOUNT_NOT_FOUND"));
        if (principal.role() == UserRole.ADMIN) {
            return account;
        }
        if (!account.getOwner().getId().equals(principal.id())) {
            throw new ForbiddenException("ACCOUNT_ACCESS_DENIED");
        }
        return account;
    }

    private UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    public record CreateAccountRequest(
            @jakarta.validation.constraints.NotBlank
            @jakarta.validation.constraints.Pattern(regexp = "^[A-Za-z]{3}$") String currency) {
    }

    public record AccountResponse(
            UUID id,
            String accountNumber,
            UUID ownerId,
            String currency,
            java.math.BigDecimal balance,
            AccountStatus status,
            java.time.Instant createdAt,
            java.time.Instant updatedAt) {
        static AccountResponse from(Account account) {
            return new AccountResponse(
                    account.getId(), account.getAccountNumber(), account.getOwner().getId(),
                    account.getCurrency(), account.getBalance(), account.getStatus(),
                    account.getCreatedAt(), account.getUpdatedAt());
        }
    }

    public record StatementEntry(
            UUID id,
            UUID transferId,
            com.portfolio.ledger.ledger.LedgerEntryType entryType,
            java.math.BigDecimal amount,
            String currency,
            java.time.Instant createdAt,
            UUID journalTransactionId,
            com.portfolio.ledger.ledger.JournalTransactionType journalTransactionType,
            String journalReference,
            UUID customerAccountId) {
        static StatementEntry from(LedgerEntry entry) {
            return new StatementEntry(
                    entry.getId(), entry.getTransfer() == null ? null : entry.getTransfer().getId(),
                    entry.getEntryType(), entry.getAmount(), entry.getCurrency(), entry.getCreatedAt(),
                    entry.getJournalTransaction().getId(), entry.getJournalTransaction().getTransactionType(),
                    entry.getJournalTransaction().getReferenceId(), entry.getAccount().getId());
        }
    }
}
