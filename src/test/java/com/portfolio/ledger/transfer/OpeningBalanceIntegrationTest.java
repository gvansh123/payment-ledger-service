package com.portfolio.ledger.transfer;

import com.portfolio.ledger.account.Account;
import com.portfolio.ledger.account.AccountRepository;
import com.portfolio.ledger.account.OpeningBalanceService;
import com.portfolio.ledger.audit.AuditService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.ledger.GeneralLedgerAccount;
import com.portfolio.ledger.ledger.GeneralLedgerAccountRepository;
import com.portfolio.ledger.ledger.GeneralLedgerAccountType;
import com.portfolio.ledger.ledger.JournalPostingService;
import com.portfolio.ledger.ledger.LedgerEntry;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.ledger.LedgerEntryType;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import jakarta.persistence.OptimisticLockException;
import org.hibernate.StaleObjectStateException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

@ExtendWith({PaymentAcceptanceIntegrationTest.DatabaseLifecycleExtension.class, SpringExtension.class})
@TestInstance(TestInstance.Lifecycle.PER_METHOD)
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock("payment-ledger-disposable-database")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ContextConfiguration(initializers = PaymentAcceptanceIntegrationTest.DatabaseTargetInitializer.class)
@Import(PaymentAcceptanceIntegrationTest.TestDatabaseConfiguration.class)
@EnabledIfEnvironmentVariable(named = "PAYMENT_LEDGER_TEST_DATABASE_URL", matches = ".+",
        disabledReason = "PostgreSQL integration tests skipped: PAYMENT_LEDGER_TEST_DATABASE_URL is not set")
class OpeningBalanceIntegrationTest {
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("app.jwt.secret", () -> Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @MockitoSpyBean AccountRepository accounts;
    @Autowired GeneralLedgerAccountRepository generalLedgerAccounts;
    @Autowired LedgerEntryRepository entries;
    @Autowired OpeningBalanceService openingBalances;
    @Autowired TransferService transferService;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoSpyBean JournalPostingService postingService;
    @MockitoSpyBean AuditService auditService;
    private final Set<UUID> createdUsers = ConcurrentHashMap.newKeySet();

    @Test
    void openingPostsBalancedEntriesAndReplaysButRejectsOtherRequests() {
        User admin = user(UserRole.ADMIN);
        Account account = account(user(UserRole.CUSTOMER), "INR");
        var first = open(admin, account, "same-key", "25");
        var replay = open(admin, account, "same-key", "25.0000");
        assertEquals(first, replay);
        assertEquals(new BigDecimal("25.0000"), accounts.findById(account.getId()).orElseThrow().getBalance());
        List<LedgerEntry> saved = entries.findAllByJournalTransaction_IdOrderByCreatedAtAsc(
                first.body().journalTransactionId());
        assertEquals(2, saved.size());
        assertTrue(saved.stream().anyMatch(entry -> entry.getEntryType() == LedgerEntryType.DEBIT
                && entry.getGeneralLedgerAccount() != null && entry.getAccount() == null));
        assertTrue(saved.stream().anyMatch(entry -> entry.getEntryType() == LedgerEntryType.CREDIT
                && entry.getAccount() != null && entry.getGeneralLedgerAccount() == null));
        assertThrows(ConflictException.class, () -> open(admin, account, "same-key", "26"));
        assertThrows(ConflictException.class, () -> open(admin, account, "different-key", "25"));
        assertEquals(1, countForUsers("SELECT count(*) FROM journal_transactions WHERE actor_id = ?"));
        assertEquals(1, countForUsers("SELECT count(*) FROM idempotency_records WHERE user_id = ?"));
        assertEquals(1, countForUsers(
                "SELECT count(*) FROM audit_logs WHERE action = 'OPENING_BALANCE_POSTED' AND actor_id = ?"));
    }

    @Test
    void committedReplayPreservesMaximumPrecisionAcrossCurrencies() {
        User admin = user(UserRole.ADMIN);
        User owner = user(UserRole.CUSTOMER);
        for (String currency : List.of("INR", "USD")) {
            Account account = account(owner, currency);
            var first = open(admin, account, "precision-" + currency, "999999999999999.9999");
            var replay = open(admin, account, "precision-" + currency, "999999999999999.9999");
            assertEquals(first, replay);
            assertEquals(new BigDecimal("999999999999999.9999"), replay.body().amount());
            assertEquals(new BigDecimal("999999999999999.9999"), replay.body().balance());
        }
    }

    @Test
    void concurrentSameKeyReplaysAndDifferentKeysCannotOpenTwice() throws Exception {
        User admin = user(UserRole.ADMIN);
        User owner = user(UserRole.CUSTOMER);
        Account sameKey = account(owner, "INR");
        List<Future<OpeningBalanceService.OpeningBalanceResult>> requests;
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            requests = List.of(
                    executor.submit(() -> { start.await(); return open(admin, sameKey, "same", "10"); }),
                    executor.submit(() -> { start.await(); return open(admin, sameKey, "same", "10"); }));
            start.countDown();
            assertEquals(requests.get(0).get(), requests.get(1).get());
        }

        Account differentKeys = account(owner, "INR");
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            requests = List.of(
                    executor.submit(() -> { start.await(); return open(admin, differentKeys, "one", "10"); }),
                    executor.submit(() -> { start.await(); return open(admin, differentKeys, "two", "10"); }));
            start.countDown();
            int successes = 0;
            int conflicts = 0;
            for (var request : requests) {
                try {
                    request.get();
                    successes++;
                } catch (ExecutionException exception) {
                    assertInstanceOf(ConflictException.class, exception.getCause());
                    conflicts++;
                }
            }
            assertEquals(1, successes);
            assertEquals(1, conflicts);
        }
        assertEquals(2, countForUsers("SELECT count(*) FROM journal_transactions WHERE actor_id = ?"));
        assertEquals(2, countForUsers("SELECT count(*) FROM idempotency_records WHERE user_id = ?"));
    }

    @Test
    void concurrentFirstProvisioningCreatesOneEquityAccountAndReusesIt() throws Exception {
        String currency = unusedCurrency();
        User admin = user(UserRole.ADMIN);
        User owner = user(UserRole.CUSTOMER);
        Account first = account(owner, currency);
        Account second = account(owner, currency);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            Future<OpeningBalanceService.OpeningBalanceResult> a =
                    executor.submit(() -> { start.await(); return open(admin, first, "first", "10"); });
            Future<OpeningBalanceService.OpeningBalanceResult> b =
                    executor.submit(() -> { start.await(); return open(admin, second, "second", "20"); });
            start.countDown();
            assertEquals(currency, a.get().body().currency());
            assertEquals(currency, b.get().body().currency());
        }

        assertEquals(1L, jdbc.queryForObject(
                "SELECT count(*) FROM general_ledger_accounts WHERE account_code = ?", Long.class,
                "OPENING_BALANCE_EQUITY_" + currency));
        assertEquals(1L, jdbc.queryForObject("""
                SELECT count(DISTINCT general_ledger_account_id)
                FROM ledger_entries WHERE general_ledger_account_id IS NOT NULL AND currency = ?
                """, Long.class, currency));
    }

    @Test
    void openingRacingWithTransferKeepsAccountsAndReversalConsistent() throws Exception {
        User admin = user(UserRole.ADMIN);
        User owner = user(UserRole.CUSTOMER);
        Account source = account(owner, "INR");
        Account destination = account(owner, "INR");
        open(admin, source, "source-opening", "50");
        CountDownLatch destinationRead = new CountDownLatch(1);
        CountDownLatch openingCommitted = new CountDownLatch(1);
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            if (destination.getAccountNumber().equals(invocation.getArgument(0))) {
                destinationRead.countDown();
                if (!openingCommitted.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Opening did not complete before transfer resumed");
                }
            }
            return result;
        }).when(accounts).findByAccountNumber(any());
        TransferService.TransferResult transfer = null;
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<TransferService.TransferResult> moving = executor.submit(() ->
                    transferService.create(UserPrincipal.from(owner), "transfer-race",
                            new TransferRequest(source.getAccountNumber(), destination.getAccountNumber(),
                                    new BigDecimal("5.0000"), "INR")));
            try {
                assertTrue(destinationRead.await(30, TimeUnit.SECONDS),
                        "Transfer did not read the destination account");
                open(admin, destination, "destination-opening", "10");
            } finally {
                openingCommitted.countDown();
            }
            try {
                transfer = moving.get(30, TimeUnit.SECONDS);
            } catch (ExecutionException exception) {
                assertTrue(isOptimisticConflict(exception.getCause()));
            }
        }
        if (transfer == null) {
            assertEquals(new BigDecimal("50.0000"), accounts.findById(source.getId()).orElseThrow().getBalance());
            assertEquals(new BigDecimal("10.0000"), accounts.findById(destination.getId()).orElseThrow().getBalance());
            assertEquals(0, countForUsers("SELECT count(*) FROM transfers WHERE initiated_by = ?"));
            assertEquals(2, countForUsers("SELECT count(*) FROM journal_transactions WHERE actor_id = ?"));
            assertEquals(0L, jdbc.queryForObject("""
                    SELECT count(*) FROM idempotency_records
                    WHERE user_id = ? AND operation = 'CREATE_TRANSFER' AND idempotency_key = 'transfer-race'
                    """, Long.class, owner.getId()));
        } else {
            assertEquals(new BigDecimal("45.0000"), accounts.findById(source.getId()).orElseThrow().getBalance());
            assertEquals(new BigDecimal("15.0000"), accounts.findById(destination.getId()).orElseThrow().getBalance());
            assertEquals(3, countForUsers("SELECT count(*) FROM journal_transactions WHERE actor_id = ?"));
            assertEquals(2L, jdbc.queryForObject("""
                    SELECT count(*) FROM ledger_entries WHERE transfer_id = ?
                        AND ((account_id = ? AND entry_type = 'DEBIT')
                          OR (account_id = ? AND entry_type = 'CREDIT'))
                    """, Long.class, transfer.body().id(), source.getId(), destination.getId()));
        }
        assertEquals(1L, jdbc.queryForObject(
                "SELECT count(*) FROM journal_transactions WHERE opening_balance_account_id = ?",
                Long.class, destination.getId()));
        assertFinancialConsistency(source, destination);
        if (transfer != null) {
            transferService.reverse(UserPrincipal.from(admin), transfer.body().id());
            assertEquals(new BigDecimal("50.0000"), accounts.findById(source.getId()).orElseThrow().getBalance());
            assertEquals(new BigDecimal("10.0000"), accounts.findById(destination.getId()).orElseThrow().getBalance());
            assertFinancialConsistency(source, destination);
        }
    }

    @Test
    void invalidBalanceFailedTransferHistoryAndInvalidEquityAreRejected() {
        User admin = user(UserRole.ADMIN);
        User owner = user(UserRole.CUSTOMER);
        Account nan = account(owner, "INR");
        jdbc.update("UPDATE accounts SET balance = CAST('NaN' AS numeric) WHERE id = ?", nan.getId());
        try {
            assertThrows(ConflictException.class, () -> open(admin, nan, "nan", "1"));
        } finally {
            jdbc.update("UPDATE accounts SET balance = 0 WHERE id = ?", nan.getId());
        }

        Account prior = account(owner, "INR");
        Account destination = account(owner, "INR");
        jdbc.update("""
                INSERT INTO transfers (reference_id, source_account_id, destination_account_id,
                    amount, currency, status, initiated_by)
                VALUES (?, ?, ?, 1, 'INR', 'FAILED', ?)
                """, UUID.randomUUID().toString(), prior.getId(), destination.getId(), owner.getId());
        assertThrows(ConflictException.class, () -> open(admin, prior, "history", "1"));

        String currency = unusedCurrency();
        String otherCurrency = currency.equals("USD") ? "INR" : "USD";
        generalLedgerAccounts.saveAndFlush(new GeneralLedgerAccount("OPENING_BALANCE_EQUITY_" + currency,
                "Incorrect currency", GeneralLedgerAccountType.EQUITY, otherCurrency));
        Account wrongEquity = account(owner, currency);
        assertThrows(ConflictException.class, () -> open(admin, wrongEquity, "wrong-gl", "1"));
        assertEquals(0, countForUsers("SELECT count(*) FROM idempotency_records WHERE user_id = ?"));
    }

    @Test
    void journalValidationFailureRollsBackReservationAndNewEquity() {
        String currency = unusedCurrency();
        User admin = user(UserRole.ADMIN);
        Account account = account(user(UserRole.CUSTOMER), currency);
        doThrow(new IllegalArgumentException("injected posting failure")).when(postingService).validate(any(), any());
        assertThrows(IllegalArgumentException.class, () -> open(admin, account, "failure", "10"));
        assertNoOpeningWrites(account, currency);
    }

    @Test
    void auditFailureRollsBackAllWritesIncludingAudit() {
        String currency = unusedCurrency();
        User admin = user(UserRole.ADMIN);
        Account account = account(user(UserRole.CUSTOMER), currency);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("injected audit failure");
        }).when(auditService).record(any(), any(), any(), any(), any());
        assertThrows(IllegalStateException.class, () -> open(admin, account, "audit-failure", "10"));
        assertNoOpeningWrites(account, currency);
    }

    @Test
    void deferredCommitFailureCannotReturnSuccessOrLeaveWrites() {
        String currency = unusedCurrency();
        User admin = user(UserRole.ADMIN);
        Account account = account(user(UserRole.CUSTOMER), currency);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            List<LedgerEntry> posting = invocation.getArgument(1);
            ReflectionTestUtils.setField(posting.getFirst(), "amount", new BigDecimal("1.0000"));
            return null;
        }).when(postingService).validate(any(), any());
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> open(admin, account, "commit-failure", "10"));
        assertTrue(causeContainsMessage(failure, "must have matching customer and equity entry amounts"));
        assertNoOpeningWrites(account, currency);
    }

    @Test
    void customerAndAmbientTransactionAreRejectedAtServiceBoundary() {
        User customer = user(UserRole.CUSTOMER);
        Account account = account(customer, "INR");
        assertThrows(AccessDeniedException.class, () -> open(customer, account, "customer", "1"));
        User admin = user(UserRole.ADMIN);
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                assertThrows(IllegalTransactionStateException.class, () -> open(admin, account, "ambient", "1")));
        assertEquals(0, countForUsers("SELECT count(*) FROM journal_transactions WHERE actor_id = ?"));
        assertEquals(0, countForUsers("SELECT count(*) FROM idempotency_records WHERE user_id = ?"));
    }

    private void assertNoOpeningWrites(Account account, String currency) {
        assertEquals(new BigDecimal("0.0000"), accounts.findById(account.getId()).orElseThrow().getBalance());
        assertEquals(0, countForUsers("SELECT count(*) FROM journal_transactions WHERE actor_id = ?"));
        assertEquals(0, countForUsers("SELECT count(*) FROM idempotency_records WHERE user_id = ?"));
        assertEquals(0, countTestLedgerEntries());
        assertEquals(0, countForUsers("SELECT count(*) FROM audit_logs WHERE actor_id = ?"));
        assertEquals(0L, jdbc.queryForObject(
                "SELECT count(*) FROM general_ledger_accounts WHERE account_code = ?", Long.class,
                "OPENING_BALANCE_EQUITY_" + currency));
    }

    private void assertFinancialConsistency(Account source, Account destination) {
        for (Account account : List.of(source, destination)) {
            BigDecimal ledgerBalance = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END), 0)
                    FROM ledger_entries WHERE account_id = ?
                    """, BigDecimal.class, account.getId());
            assertEquals(0, accounts.findById(account.getId()).orElseThrow().getBalance().compareTo(ledgerBalance));
        }
        assertEquals(0, countForUsers("""
                SELECT count(*) FROM (
                    SELECT e.journal_transaction_id
                    FROM ledger_entries e JOIN journal_transactions j ON j.id = e.journal_transaction_id
                    WHERE j.actor_id = ? GROUP BY e.journal_transaction_id
                    HAVING count(*) <> 2
                        OR SUM(CASE WHEN e.entry_type = 'DEBIT' THEN e.amount ELSE -e.amount END) <> 0
                ) invalid
                """));
        assertEquals(countForUsers("SELECT count(*) FROM journal_transactions WHERE actor_id = ?") * 2,
                countTestLedgerEntries());
    }

    private boolean isOptimisticConflict(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof OptimisticLockingFailureException
                    || cause instanceof OptimisticLockException || cause instanceof StaleObjectStateException) {
                return true;
            }
        }
        return false;
    }

    private User user(UserRole role) {
        User user = users.saveAndFlush(new User(UUID.randomUUID() + "@example.test", "hash", role));
        createdUsers.add(user.getId());
        return user;
    }

    private long countForUsers(String sql) {
        long count = 0;
        for (UUID userId : createdUsers) {
            Long result = jdbc.queryForObject(sql, Long.class, userId);
            if (result == null) {
                throw new IllegalStateException("Count query returned null");
            }
            count += result;
        }
        return count;
    }

    private long countTestLedgerEntries() {
        return countForUsers("""
                SELECT count(*) FROM ledger_entries e
                JOIN journal_transactions j ON j.id = e.journal_transaction_id WHERE j.actor_id = ?
                """);
    }

    private boolean causeContainsMessage(Throwable failure, String message) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(message)) {
                return true;
            }
        }
        return false;
    }

    private Account account(User owner, String currency) {
        return accounts.saveAndFlush(new Account(
                "ACC" + UUID.randomUUID().toString().replace("-", "").substring(0, 12), owner, currency));
    }

    private OpeningBalanceService.OpeningBalanceResult open(User user, Account account, String key, String amount) {
        UserPrincipal principal = UserPrincipal.from(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        try {
            return openingBalances.open(principal, account.getId(), key, new BigDecimal(amount));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String unusedCurrency() {
        for (int attempt = 0; attempt < 100; attempt++) {
            int value = ThreadLocalRandom.current().nextInt(26 * 26 * 26);
            String currency = "" + (char) ('A' + value / (26 * 26))
                    + (char) ('A' + value / 26 % 26) + (char) ('A' + value % 26);
            if (currency.equals("INR") || currency.equals("USD")) {
                continue;
            }
            Long count = jdbc.queryForObject("SELECT count(*) FROM general_ledger_accounts WHERE account_code = ?",
                    Long.class, "OPENING_BALANCE_EQUITY_" + currency);
            if (count != null && count == 0) {
                return currency;
            }
        }
        throw new IllegalStateException("Could not find an unused test currency");
    }
}
