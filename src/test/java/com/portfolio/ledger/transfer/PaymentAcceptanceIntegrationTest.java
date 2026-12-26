package com.portfolio.ledger.transfer;

import com.portfolio.ledger.account.Account;
import com.portfolio.ledger.account.AccountRepository;
import com.portfolio.ledger.account.AccountService;
import com.portfolio.ledger.account.AccountReconciliationService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.idempotency.IdempotencyRecordRepository;
import com.portfolio.ledger.ledger.LedgerEntry;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.ledger.LedgerEntryType;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfEnvironmentVariable(named = "PAYMENT_LEDGER_TEST_DATABASE_URL", matches = "jdbc:postgresql:.+")
class PaymentAcceptanceIntegrationTest {
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("PAYMENT_LEDGER_TEST_DATABASE_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("PAYMENT_LEDGER_TEST_DATABASE_USERNAME"));
        registry.add("spring.datasource.password", () -> System.getenv("PAYMENT_LEDGER_TEST_DATABASE_PASSWORD"));
        registry.add("app.jwt.secret", () -> java.util.Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
    }

    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    UserRepository userRepository;
    @Autowired
    AccountRepository accountRepository;
    @Autowired
    TransferRepository transferRepository;
    @Autowired
    LedgerEntryRepository ledgerEntryRepository;
    @Autowired
    IdempotencyRecordRepository idempotencyRepository;
    @Autowired
    TransferService transferService;
    @Autowired
    AccountService accountService;
    @Autowired
    AccountReconciliationService reconciliationService;

    @BeforeEach
    void clearDatabase() {
        jdbcTemplate.execute("""
                TRUNCATE TABLE audit_logs, idempotency_records, ledger_entries, transfers, accounts, users
                RESTART IDENTITY CASCADE
                """);
    }

    @Test
    void identicalIdempotencyRetriesCreateOnlyOneTransferAndTwoEntries() {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account destination = createAccount(user);
        fundForTest(source, user, new BigDecimal("1000.0000"));
        TransferRequest request = request(source, destination, "100.0000");

        List<TransferService.TransferResult> responses = new ArrayList<>();
        for (int attempt = 0; attempt < 10; attempt++) {
            responses.add(transferService.create(UserPrincipal.from(user), "retry-key", request));
        }

        UUID transferId = responses.getFirst().body().id();
        assertTrue(responses.stream().allMatch(response -> response.body().id().equals(transferId)));
        assertEquals(2, ledgerEntryRepository.findAllByTransfer_IdOrderByCreatedAtAsc(transferId).size());
        assertEquals(1, idempotencyRepository.count());
        assertEquals(2, transferRepository.count()); // One fixture funding transfer plus one posted transfer.
    }

    @Test
    void reusingKeyWithDifferentPayloadDoesNotChangeBalances() {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account destination = createAccount(user);
        fundForTest(source, user, new BigDecimal("1000.0000"));
        UserPrincipal principal = UserPrincipal.from(user);

        transferService.create(principal, "payload-key", request(source, destination, "100.0000"));
        BigDecimal sourceBalance = reload(source).getBalance();
        BigDecimal destinationBalance = reload(destination).getBalance();

        assertThrows(ConflictException.class, () -> transferService.create(
                principal, "payload-key", request(source, destination, "101.0000")));

        assertEquals(sourceBalance, reload(source).getBalance());
        assertEquals(destinationBalance, reload(destination).getBalance());
    }

    @Test
    void concurrentTransfersCannotOverspendSourceAccount() throws Exception {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account firstDestination = createAccount(user);
        Account secondDestination = createAccount(user);
        fundForTest(source, user, new BigDecimal("10000.0000"));
        UserPrincipal principal = UserPrincipal.from(user);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<TransferService.TransferResult> first = executor.submit(() -> {
            ready.countDown();
            start.await();
            return transferService.create(principal, "overspend-7k", request(source, firstDestination, "7000"));
        });
        Future<TransferService.TransferResult> second = executor.submit(() -> {
            ready.countDown();
            start.await();
            return transferService.create(principal, "overspend-6k", request(source, secondDestination, "6000"));
        });

        try {
            ready.await();
            start.countDown();
            int successful = 0;
            int rejected = 0;
            for (Future<TransferService.TransferResult> result : List.of(first, second)) {
                try {
                    result.get();
                    successful++;
                } catch (ExecutionException exception) {
                    assertInstanceOf(ConflictException.class, exception.getCause());
                    rejected++;
                }
            }
            assertEquals(1, successful);
            assertEquals(1, rejected);
            assertTrue(List.of(new BigDecimal("3000.0000"), new BigDecimal("4000.0000"))
                    .contains(reload(source).getBalance()));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void ledgerInsertFailureRollsBackBothBalancesAndTransfer() {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account destination = createAccount(user);
        fundForTest(source, user, new BigDecimal("500.0000"));
        BigDecimal originalSource = reload(source).getBalance();
        BigDecimal originalDestination = reload(destination).getBalance();
        long originalTransferCount = transferRepository.count();
        jdbcTemplate.execute("""
                CREATE FUNCTION reject_test_ledger_insert() RETURNS trigger AS $$
                BEGIN
                    NEW.amount := -1;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql
                """);
        jdbcTemplate.execute("""
                CREATE TRIGGER trg_reject_test_ledger_insert
                BEFORE INSERT ON ledger_entries
                FOR EACH ROW EXECUTE FUNCTION reject_test_ledger_insert()
                """);

        try {
            assertThrows(DataIntegrityViolationException.class, () -> transferService.create(
                    UserPrincipal.from(user), "rollback-key", request(source, destination, "25")));
        } finally {
            jdbcTemplate.execute("DROP TRIGGER trg_reject_test_ledger_insert ON ledger_entries");
            jdbcTemplate.execute("DROP FUNCTION reject_test_ledger_insert()");
        }

        assertEquals(originalSource, reload(source).getBalance());
        assertEquals(originalDestination, reload(destination).getBalance());
        assertEquals(originalTransferCount, transferRepository.count());
    }

    @Test
    void reversalAddsCompensatingEntriesAndRestoresBalances() {
        User customer = createUser(UserRole.CUSTOMER);
        User admin = createUser(UserRole.ADMIN);
        Account source = createAccount(customer);
        Account destination = createAccount(customer);
        fundForTest(source, customer, new BigDecimal("1000.0000"));
        TransferService.TransferResult original = transferService.create(
                UserPrincipal.from(customer), "reverse-source", request(source, destination, "150"));
        List<LedgerEntry> originalEntries =
                ledgerEntryRepository.findAllByTransfer_IdOrderByCreatedAtAsc(original.body().id());

        TransferService.TransferResult reversal =
                transferService.reverse(UserPrincipal.from(admin), original.body().id());

        assertEquals(new BigDecimal("1000.0000"), reload(source).getBalance());
        assertEquals(new BigDecimal("0.0000"), reload(destination).getBalance());
        assertEquals(TransferStatus.REVERSED,
                transferRepository.findById(original.body().id()).orElseThrow().getStatus());
        assertEquals(2, ledgerEntryRepository.findAllByTransfer_IdOrderByCreatedAtAsc(reversal.body().id()).size());
        assertEquals(originalEntries.stream().map(LedgerEntry::getId).toList(),
                ledgerEntryRepository.findAllByTransfer_IdOrderByCreatedAtAsc(original.body().id())
                        .stream().map(LedgerEntry::getId).toList());
    }

    @Test
    void customersCannotViewOrTransferFromAnotherUsersAccount() {
        User userA = createUser(UserRole.CUSTOMER);
        User userB = createUser(UserRole.CUSTOMER);
        Account sourceB = createAccount(userB);
        Account destinationA = createAccount(userA);
        fundForTest(sourceB, userB, new BigDecimal("300.0000"));

        assertThrows(ForbiddenException.class, () -> accountService.get(
                UserPrincipal.from(userA), sourceB.getId().toString()));
        assertThrows(ForbiddenException.class, () -> transferService.create(
                UserPrincipal.from(userA), "unauthorized-key", request(sourceB, destinationA, "10")));
    }

    @Test
    void allAccountBalancesReconcileWithLedgerEntries() {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account destination = createAccount(user);
        fundForTest(source, user, new BigDecimal("1000.0000"));
        transferService.create(UserPrincipal.from(user), "reconcile-key", request(source, destination, "300"));

        List<AccountReconciliationService.ReconciliationResult> results = reconciliationService.reconcileAll();

        assertFalse(results.isEmpty());
        assertTrue(results.stream().allMatch(AccountReconciliationService.ReconciliationResult::reconciled));
    }

    private User createUser(UserRole role) {
        return userRepository.saveAndFlush(new User(
                UUID.randomUUID() + "@example.test", "test-password-hash", role));
    }

    private Account createAccount(User owner) {
        return accountRepository.saveAndFlush(new Account(
                "ACC" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                owner, "INR"));
    }

    private void fundForTest(Account account, User user, BigDecimal amount) {
        // Test-only opening funds; production has no funding endpoint in the specification.
        Account counterparty = createAccount(user);
        account.credit(amount);
        accountRepository.saveAndFlush(account);
        Transfer funding = transferRepository.saveAndFlush(new Transfer(
                "FUND-" + UUID.randomUUID(), account, counterparty, amount, "INR", user));
        ledgerEntryRepository.saveAll(List.of(
                new LedgerEntry(funding, account, LedgerEntryType.CREDIT, amount, "INR")));
    }

    private TransferRequest request(Account source, Account destination, String amount) {
        return new TransferRequest(
                source.getAccountNumber(), destination.getAccountNumber(), new BigDecimal(amount), "INR");
    }

    private Account reload(Account account) {
        return accountRepository.findById(account.getId()).orElseThrow();
    }
}
