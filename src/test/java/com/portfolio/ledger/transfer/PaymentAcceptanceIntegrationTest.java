package com.portfolio.ledger.transfer;

import com.portfolio.ledger.account.Account;
import com.portfolio.ledger.account.AccountRepository;
import com.portfolio.ledger.account.AccountService;
import com.portfolio.ledger.account.AccountReconciliationService;
import com.portfolio.ledger.account.JournalReconciliationService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.ledger.LedgerEntry;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.ledger.LedgerEntryType;
import com.portfolio.ledger.ledger.GeneralLedgerAccount;
import com.portfolio.ledger.ledger.GeneralLedgerAccountRepository;
import com.portfolio.ledger.ledger.GeneralLedgerAccountType;
import com.portfolio.ledger.ledger.JournalPostingService;
import com.portfolio.ledger.ledger.JournalTransaction;
import com.portfolio.ledger.ledger.JournalTransactionRepository;
import com.portfolio.ledger.ledger.JournalTransactionType;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationInitializer;
import org.springframework.boot.autoconfigure.orm.jpa.EntityManagerFactoryBuilderCustomizer;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.orm.jpa.EntityManagerFactoryBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.orm.jpa.JpaVendorAdapter;
import org.springframework.orm.jpa.persistenceunit.PersistenceUnitManager;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
class PaymentAcceptanceIntegrationTest {
    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("app.jwt.secret", () -> java.util.Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
    }

    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    PlatformTransactionManager transactionManager;
    @Autowired
    UserRepository userRepository;
    @Autowired
    AccountRepository accountRepository;
    @Autowired
    TransferRepository transferRepository;
    @Autowired
    LedgerEntryRepository ledgerEntryRepository;
    @Autowired
    JournalTransactionRepository journalTransactionRepository;
    @Autowired
    GeneralLedgerAccountRepository generalLedgerAccountRepository;
    @Autowired
    JournalPostingService journalPostingService;
    @Autowired
    TransferService transferService;
    @Autowired
    AccountService accountService;
    @Autowired
    AccountReconciliationService reconciliationService;
    @Autowired
    JournalReconciliationService journalReconciliationService;
    @Autowired
    EntityManagerFactory entityManagerFactory;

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
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM idempotency_records WHERE user_id = ?", Long.class, user.getId()));
        assertEquals(1L, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM transfers WHERE initiated_by = ?", Long.class, user.getId()));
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
        long originalTransferCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM transfers WHERE initiated_by = ?", Long.class, user.getId());
        long originalJournalCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM journal_transactions WHERE actor_id = ?", Long.class, user.getId());
        long originalLedgerEntryCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ledger_entries WHERE account_id = ?", Long.class, source.getId());
        withLedgerInsertFailure(jdbcTemplate, source.getId(), destination.getId(), () ->
                assertThrows(DataIntegrityViolationException.class, () -> transferService.create(
                        UserPrincipal.from(user), "rollback-key", request(source, destination, "25"))));

        assertEquals(originalSource, reload(source).getBalance());
        assertEquals(originalDestination, reload(destination).getBalance());
        assertEquals(originalTransferCount, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM transfers WHERE initiated_by = ?", Long.class, user.getId()));
        assertEquals(originalJournalCount, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM journal_transactions WHERE actor_id = ?", Long.class, user.getId()));
        assertEquals(originalLedgerEntryCount,
                jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM ledger_entries WHERE account_id = ?", Long.class, source.getId()));
    }

    static void withLedgerInsertFailure(JdbcTemplate jdbc, UUID source, UUID destination, Runnable test) {
        try (Cleanup function = createFailureFunction(jdbc);
             Cleanup trigger = createFailureTrigger(jdbc, source, destination)) {
            test.run();
        }
    }

    private static Cleanup createFailureFunction(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE FUNCTION reject_test_ledger_insert() RETURNS trigger AS $$
                BEGIN
                    NEW.amount := -1;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql
                """);
        return () -> jdbc.execute("DROP FUNCTION reject_test_ledger_insert()");
    }

    private static Cleanup createFailureTrigger(JdbcTemplate jdbc, UUID source, UUID destination) {
        jdbc.execute("""
                CREATE TRIGGER trg_reject_test_ledger_insert
                BEFORE INSERT ON ledger_entries
                FOR EACH ROW
                WHEN (NEW.account_id = '%s'::uuid OR NEW.account_id = '%s'::uuid)
                EXECUTE FUNCTION reject_test_ledger_insert()
                """.formatted(source, destination));
        return () -> jdbc.execute("DROP TRIGGER trg_reject_test_ledger_insert ON ledger_entries");
    }

    @FunctionalInterface
    interface Cleanup extends AutoCloseable {
        @Override
        void close();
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
        UUID originalTransferId = original.body().id();
        UUID originalJournalId = journalIdForTransfer(originalTransferId);
        JournalTransaction originalJournalBefore =
                journalTransactionRepository.findById(originalJournalId).orElseThrow();
        UUID originalJournalActorIdBefore = journalActorId(originalJournalId);
        List<LedgerEntry> originalEntries =
                ledgerEntryRepository.findAllByTransfer_IdOrderByCreatedAtAsc(originalTransferId);

        TransferService.TransferResult reversal =
                transferService.reverse(UserPrincipal.from(admin), originalTransferId);
        assertEquals(transferRepository.findById(reversal.body().id()).orElseThrow().getCreatedAt(),
                reversal.body().createdAt());
        assertEquals(0, reversal.body().createdAt().getNano() % 1_000);
        assertTrue(reversal.body().createdAt().toString().endsWith("Z"));
        UUID reversalJournalId = journalIdForTransfer(reversal.body().id());
        JournalTransaction originalJournalAfter =
                journalTransactionRepository.findById(originalJournalId).orElseThrow();
        UUID originalJournalActorIdAfter = journalActorId(originalJournalId);
        JournalTransaction reversalJournal =
                journalTransactionRepository.findById(reversalJournalId).orElseThrow();

        assertEquals(new BigDecimal("1000.0000"), reload(source).getBalance());
        assertEquals(new BigDecimal("0.0000"), reload(destination).getBalance());
        assertEquals(TransferStatus.REVERSED,
                transferRepository.findById(originalTransferId).orElseThrow().getStatus());
        assertNotEquals(originalJournalId, reversalJournalId);
        assertEquals(JournalTransactionType.REVERSAL, reversalJournal.getTransactionType());
        assertEquals(originalJournalBefore.getReferenceId(), originalJournalAfter.getReferenceId());
        assertEquals(originalJournalBefore.getTransactionType(), originalJournalAfter.getTransactionType());
        assertEquals(originalJournalBefore.getDescription(), originalJournalAfter.getDescription());
        assertEquals(originalJournalBefore.getCurrency(), originalJournalAfter.getCurrency());
        assertEquals(originalJournalBefore.getCreatedAt(), originalJournalAfter.getCreatedAt());
        assertEquals(originalJournalActorIdBefore, originalJournalActorIdAfter);
        assertEquals(2, ledgerEntryRepository.findAllByTransfer_IdOrderByCreatedAtAsc(reversal.body().id()).size());
        assertEquals(originalEntries.stream().map(LedgerEntry::getId).toList(),
                ledgerEntryRepository.findAllByTransfer_IdOrderByCreatedAtAsc(originalTransferId)
                        .stream().map(LedgerEntry::getId).toList());
        assertTrue(journalReconciliationService.reconcile(PageRequest.of(0, 20)).isEmpty());
        assertTrue(reconciliationService.reconcileAll().stream()
                .allMatch(AccountReconciliationService.ReconciliationResult::accountingIntegrity));
    }

    @Test
    void openingBalanceJournalCannotBeAssociatedWithTransfer() {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account destination = createAccount(user);
        UUID journalId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();

        RuntimeException exception = assertThrows(RuntimeException.class, () ->
                new TransactionTemplate(transactionManager).execute(status -> {
                    jdbcTemplate.update("""
                            INSERT INTO journal_transactions (
                                id, reference_id, transaction_type, currency, opening_balance_account_id
                            )
                            VALUES (?, ?, 'OPENING_BALANCE', 'INR', ?)
                            """, journalId, "opening-test-" + journalId, source.getId());
                    jdbcTemplate.update("""
                            INSERT INTO transfers (
                                id, reference_id, source_account_id, destination_account_id,
                                amount, currency, status, initiated_by, journal_transaction_id
                            )
                            VALUES (?, ?, ?, ?, 1.0000, 'INR', 'SUCCESS', ?, ?)
                            """, transferId, "transfer-test-" + transferId,
                            source.getId(), destination.getId(), user.getId(), journalId);
                    return null;
                }));

        assertTrue(causeContainsMessage(exception, "cannot be associated with a transfer"),
                exception.toString());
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
        assertTrue(results.stream().allMatch(AccountReconciliationService.ReconciliationResult::accountingIntegrity));
        assertTrue(journalReconciliationService.reconcile(PageRequest.of(0, 20)).isEmpty());
    }

    @Test
    void statementsIncludeOpeningAndTransferEntriesAcrossPages() {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account destination = createAccount(user);
        fundForTest(source, user, new BigDecimal("100.0000"));
        transferService.create(UserPrincipal.from(user), "statement-1", request(source, destination, "10"));
        transferService.create(UserPrincipal.from(user), "statement-2", request(source, destination, "10"));

        var statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        boolean statisticsWereEnabled = statistics.isStatisticsEnabled();
        statistics.setStatisticsEnabled(true);
        statistics.clear();
        org.springframework.data.domain.Page<AccountService.StatementEntry> first;
        try {
            first = accountService.statement(UserPrincipal.from(user), source.getId().toString(), PageRequest.of(0, 2));
            assertTrue(statistics.getPrepareStatementCount() <= 4, "Statement query should not fetch each journal");
        } finally {
            statistics.setStatisticsEnabled(statisticsWereEnabled);
        }
        var second = accountService.statement(UserPrincipal.from(user), source.getId().toString(), PageRequest.of(1, 2));
        List<AccountService.StatementEntry> entries = new ArrayList<>(first.getContent());
        entries.addAll(second.getContent());

        assertEquals(3, first.getTotalElements());
        assertEquals(3, entries.size());
        assertTrue(entries.stream().allMatch(entry -> entry.customerAccountId().equals(source.getId())
                && entry.journalTransactionId() != null && entry.journalReference() != null));
        assertEquals(1, entries.stream().filter(entry -> entry.transferId() == null
                && entry.journalTransactionType() == JournalTransactionType.OPENING_BALANCE).count());
        assertEquals(2, entries.stream().filter(entry -> entry.transferId() != null
                && entry.journalTransactionType() == JournalTransactionType.TRANSFER).count());
        for (int i = 1; i < entries.size(); i++) {
            var previous = entries.get(i - 1);
            var current = entries.get(i);
            assertTrue(previous.createdAt().isAfter(current.createdAt())
                    || previous.createdAt().equals(current.createdAt())
                    && previous.id().toString().compareTo(current.id().toString()) > 0);
        }
        User other = createUser(UserRole.CUSTOMER);
        assertThrows(ForbiddenException.class, () -> accountService.statement(
                UserPrincipal.from(other), source.getId().toString(), PageRequest.of(0, 2)));
    }

    @Test
    void statementUsesEntryIdToBreakTimestampTiesAcrossPages() {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account destination = createAccount(user);
        UUID lowerEntryId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID higherEntryId = UUID.fromString("00000000-0000-0000-0000-000000000002");
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (UUID entryId : List.of(lowerEntryId, higherEntryId)) {
                UUID journalId = UUID.randomUUID();
                UUID transferId = UUID.randomUUID();
                jdbcTemplate.update("""
                        INSERT INTO journal_transactions (id, reference_id, transaction_type, currency)
                        VALUES (?, ?, 'TRANSFER', 'INR')
                        """, journalId, "tie-journal-" + journalId);
                jdbcTemplate.update("""
                        INSERT INTO transfers (id, reference_id, source_account_id, destination_account_id,
                            amount, currency, status, initiated_by, journal_transaction_id)
                        VALUES (?, ?, ?, ?, 1.0000, 'INR', 'SUCCESS', ?, ?)
                        """, transferId, "tie-transfer-" + transferId,
                        source.getId(), destination.getId(), user.getId(), journalId);
                jdbcTemplate.update("""
                        INSERT INTO ledger_entries
                            (id, journal_transaction_id, transfer_id, account_id, entry_type, amount, currency, created_at)
                        VALUES (?, ?, ?, ?, 'DEBIT', 1.0000, 'INR', TIMESTAMPTZ '2026-01-01 00:00:00+00'),
                               (?, ?, ?, ?, 'CREDIT', 1.0000, 'INR', TIMESTAMPTZ '2026-01-01 00:00:00+00')
                        """, entryId, journalId, transferId, source.getId(),
                        UUID.randomUUID(), journalId, transferId, destination.getId());
            }
            assertEquals(higherEntryId, accountService.statement(
                    UserPrincipal.from(user), source.getId().toString(), PageRequest.of(0, 1))
                    .getContent().getFirst().id());
            assertEquals(lowerEntryId, accountService.statement(
                    UserPrincipal.from(user), source.getId().toString(), PageRequest.of(1, 1))
                    .getContent().getFirst().id());
            status.setRollbackOnly();
        });
    }

    @Test
    void reconciliationSeparatelyReportsBalanceMismatchAndEmptyAccounts() {
        User user = createUser(UserRole.CUSTOMER);
        Account account = createAccount(user);
        Account empty = createAccount(user);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.update("UPDATE accounts SET balance = 10.0000 WHERE id = ?", account.getId());
            var results = reconciliationService.reconcileAll();
            var mismatch = results.stream().filter(result -> result.accountId().equals(account.getId()))
                    .findFirst().orElseThrow();
            var emptyResult = results.stream().filter(result -> result.accountId().equals(empty.getId()))
                    .findFirst().orElseThrow();
            assertFalse(mismatch.reconciled());
            assertTrue(mismatch.accountingIntegrity());
            assertTrue(mismatch.reconciliationIssues().contains("BALANCE_MISMATCH"));
            assertTrue(emptyResult.reconciled());
            assertTrue(emptyResult.accountingIntegrity());
            status.setRollbackOnly();
        });
    }

    @Test
    void reconciliationReportsNanBalanceWithoutHidingOtherAccounts() {
        User user = createUser(UserRole.CUSTOMER);
        Account invalid = createAccount(user);
        Account empty = createAccount(user);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.update("UPDATE accounts SET balance = CAST('NaN' AS numeric) WHERE id = ?", invalid.getId());
            var results = reconciliationService.reconcileAll();
            var invalidResult = results.stream().filter(result -> result.accountId().equals(invalid.getId()))
                    .findFirst().orElseThrow();
            var emptyResult = results.stream().filter(result -> result.accountId().equals(empty.getId()))
                    .findFirst().orElseThrow();
            assertNull(invalidResult.accountBalance());
            assertFalse(invalidResult.reconciled());
            assertFalse(invalidResult.accountingIntegrity());
            assertTrue(invalidResult.reconciliationIssues().contains("INVALID_ACCOUNT_BALANCE"));
            assertTrue(emptyResult.reconciled());
            assertTrue(emptyResult.accountingIntegrity());
            status.setRollbackOnly();
        });
    }

    @Test
    void reconciliationDetectsDeferredUnbalancedOpeningJournalAndPaginatesIssues() {
        User user = createUser(UserRole.CUSTOMER);
        Account firstAccount = createAccount(user);
        Account secondAccount = createAccount(user);
        GeneralLedgerAccount equity = generalLedgerAccountRepository
                .findByAccountCodeAndCurrency("OPENING_BALANCE_EQUITY_INR", "INR")
                .orElseGet(() -> generalLedgerAccountRepository.saveAndFlush(new GeneralLedgerAccount(
                        "OPENING_BALANCE_EQUITY_INR", "Opening Balance Equity (INR)",
                        GeneralLedgerAccountType.EQUITY, "INR")));
        UUID firstJournal = UUID.randomUUID();
        UUID secondJournal = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            for (var pair : List.of(Map.entry(firstJournal, firstAccount.getId()),
                    Map.entry(secondJournal, secondAccount.getId()))) {
                jdbcTemplate.update("""
                        INSERT INTO journal_transactions
                            (id, reference_id, transaction_type, currency, opening_balance_account_id)
                        VALUES (?, ?, 'OPENING_BALANCE', 'INR', ?)
                        """, pair.getKey(), "unbalanced-" + pair.getKey(), pair.getValue());
                jdbcTemplate.update("""
                        INSERT INTO ledger_entries
                            (journal_transaction_id, account_id, entry_type, amount, currency)
                        VALUES (?, ?, 'CREDIT', 1.0000, 'INR')
                        """, pair.getKey(), pair.getValue());
                jdbcTemplate.update("""
                        INSERT INTO ledger_entries
                            (journal_transaction_id, general_ledger_account_id, entry_type, amount, currency)
                        VALUES (?, ?, 'DEBIT', 2.0000, 'INR')
                        """, pair.getKey(), equity.getId());
            }
            var first = journalReconciliationService.reconcile(PageRequest.of(0, 1));
            var second = journalReconciliationService.reconcile(PageRequest.of(1, 1));
            var beyondLast = journalReconciliationService.reconcile(PageRequest.of(2, 1));
            assertEquals(2, first.getTotalElements());
            assertEquals(2, beyondLast.getTotalElements());
            assertTrue(beyondLast.isEmpty());
            assertEquals(1, first.getNumberOfElements());
            assertEquals(1, second.getNumberOfElements());
            assertNotEquals(first.getContent().getFirst().subjectId(), second.getContent().getFirst().subjectId());
            assertTrue(first.getContent().getFirst().issues().contains("UNBALANCED"));
            assertTrue(first.getContent().getFirst().issues().contains("INVALID_OPENING_BALANCE"));
            status.setRollbackOnly();
        });
    }

    @Test
    void reconciliationDetectsDeferredTransferEntryMismatch() {
        User user = createUser(UserRole.CUSTOMER);
        Account source = createAccount(user);
        Account destination = createAccount(user);
        UUID journalId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.update("""
                    INSERT INTO journal_transactions (id, reference_id, transaction_type, currency)
                    VALUES (?, ?, 'TRANSFER', 'INR')
                    """, journalId, "bad-journal-" + journalId);
            jdbcTemplate.update("""
                    INSERT INTO transfers (id, reference_id, source_account_id, destination_account_id,
                        amount, currency, status, initiated_by, journal_transaction_id)
                    VALUES (?, ?, ?, ?, 3.0000, 'INR', 'SUCCESS', ?, ?)
                    """, transferId, "bad-transfer-" + transferId,
                    source.getId(), destination.getId(), user.getId(), journalId);
            jdbcTemplate.update("""
                    INSERT INTO ledger_entries (journal_transaction_id, transfer_id, account_id, entry_type, amount, currency)
                    VALUES (?, ?, ?, 'DEBIT', 2.0000, 'INR'), (?, ?, ?, 'CREDIT', 2.0000, 'INR')
                    """, journalId, transferId, source.getId(), journalId, transferId, destination.getId());
            var page = journalReconciliationService.reconcile(PageRequest.of(0, 20));
            assertTrue(page.getContent().stream().anyMatch(issue -> issue.subjectId().equals(journalId)
                    && issue.issues().contains("INVALID_TRANSFER_ENTRIES")));
            assertTrue(reconciliationService.reconcileAll().stream()
                    .filter(result -> result.accountId().equals(source.getId()))
                    .anyMatch(result -> !result.accountingIntegrity()
                            && result.reconciliationIssues().contains("INVALID_TRANSFER_ENTRIES")));
            status.setRollbackOnly();
        });
    }

    @Test
    void reconciliationDoesNotSumAnotherCurrencyIntoAnAccountBalance() {
        User user = createUser(UserRole.CUSTOMER);
        Account account = createAccount(user);
        GeneralLedgerAccount equity = generalLedgerAccountRepository
                .findByAccountCodeAndCurrency("OPENING_BALANCE_EQUITY_USD", "USD")
                .orElseGet(() -> generalLedgerAccountRepository.saveAndFlush(new GeneralLedgerAccount(
                        "OPENING_BALANCE_EQUITY_USD", "Opening Balance Equity (USD)",
                        GeneralLedgerAccountType.EQUITY, "USD")));
        UUID journalId = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            jdbcTemplate.update("""
                    INSERT INTO journal_transactions
                        (id, reference_id, transaction_type, currency, opening_balance_account_id)
                    VALUES (?, ?, 'OPENING_BALANCE', 'USD', ?)
                    """, journalId, "currency-mismatch-" + journalId, account.getId());
            jdbcTemplate.update("""
                    INSERT INTO ledger_entries
                        (journal_transaction_id, account_id, entry_type, amount, currency)
                    VALUES (?, ?, 'CREDIT', 1.0000, 'USD')
                    """, journalId, account.getId());
            jdbcTemplate.update("""
                    INSERT INTO ledger_entries
                        (journal_transaction_id, general_ledger_account_id, entry_type, amount, currency)
                    VALUES (?, ?, 'DEBIT', 1.0000, 'USD')
                    """, journalId, equity.getId());
            var result = reconciliationService.reconcileAll().stream()
                    .filter(item -> item.accountId().equals(account.getId())).findFirst().orElseThrow();
            assertEquals(0, result.ledgerBalance().compareTo(BigDecimal.ZERO));
            assertFalse(result.reconciled());
            assertFalse(result.currencyConsistent());
            assertFalse(result.accountingIntegrity());
            assertTrue(result.reconciliationIssues().contains("CURRENCY_MISMATCH"));
            status.setRollbackOnly();
        });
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
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            Account managedAccount = accountRepository.findById(account.getId()).orElseThrow();
            managedAccount.credit(amount);
            accountRepository.saveAndFlush(managedAccount);
            String accountCode = "OPENING_BALANCE_EQUITY_INR";
            GeneralLedgerAccount equity = generalLedgerAccountRepository
                    .findByAccountCodeAndCurrency(accountCode, "INR")
                    .orElseGet(() -> generalLedgerAccountRepository.saveAndFlush(new GeneralLedgerAccount(
                            accountCode, "Opening Balance Equity (INR)", GeneralLedgerAccountType.EQUITY, "INR")));
            JournalTransaction journal = journalTransactionRepository.saveAndFlush(new JournalTransaction(
                    "TEST-OPENING-BALANCE-" + UUID.randomUUID(), JournalTransactionType.OPENING_BALANCE,
                    "Test opening balance", "INR", user, managedAccount));
            List<LedgerEntry> entries = List.of(
                    new LedgerEntry(journal, null, managedAccount, null, LedgerEntryType.CREDIT, amount, "INR"),
                    new LedgerEntry(journal, null, null, equity, LedgerEntryType.DEBIT, amount, "INR"));
            journalPostingService.validate(journal, entries);
            ledgerEntryRepository.saveAll(entries);
        });
    }

    private TransferRequest request(Account source, Account destination, String amount) {
        return new TransferRequest(
                source.getAccountNumber(), destination.getAccountNumber(), new BigDecimal(amount), "INR");
    }

    private Account reload(Account account) {
        return accountRepository.findById(account.getId()).orElseThrow();
    }

    private UUID journalIdForTransfer(UUID transferId) {
        return jdbcTemplate.queryForObject(
                "SELECT journal_transaction_id FROM transfers WHERE id = ?", UUID.class, transferId);
    }

    private UUID journalActorId(UUID journalId) {
        return jdbcTemplate.queryForObject(
                "SELECT actor_id FROM journal_transactions WHERE id = ?", UUID.class, journalId);
    }

    static void verifyFreshDatabase(Connection connection) throws SQLException {
        verifyConnection(connection);
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("""
                        SELECT EXISTS (SELECT 1 FROM users)
                            OR EXISTS (SELECT 1 FROM accounts)
                            OR EXISTS (SELECT 1 FROM transfers)
                            OR EXISTS (SELECT 1 FROM journal_transactions)
                            OR EXISTS (SELECT 1 FROM ledger_entries)
                            OR EXISTS (SELECT 1 FROM general_ledger_accounts)
                            OR EXISTS (SELECT 1 FROM idempotency_records)
                            OR EXISTS (SELECT 1 FROM audit_logs)
                        """)) {
            if (!result.next() || result.getBoolean(1)) {
                throw new SQLException("Integration tests require a fresh disposable test database");
            }
        }
    }

    static void verifyUninitializedDatabase(Connection connection) throws SQLException {
        verifyConnection(connection);
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("""
                        SELECT object_kind, object_name FROM (
                            SELECT 'schema' AS object_kind, n.nspname AS object_name
                            FROM pg_catalog.pg_namespace n
                            WHERE n.nspname NOT IN ('public', 'information_schema')
                              AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'relation', n.nspname || '.' || c.relname
                            FROM pg_catalog.pg_class c
                            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'routine', n.nspname || '.' || p.proname
                            FROM pg_catalog.pg_proc p
                            JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'type', n.nspname || '.' || t.typname
                            FROM pg_catalog.pg_type t
                            JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                              AND t.typtype IN ('b', 'c', 'd', 'e', 'r', 'm') AND t.typelem = 0
                            UNION ALL
                            SELECT 'extension', e.extname FROM pg_catalog.pg_extension e
                            WHERE e.extname <> 'plpgsql'
                            UNION ALL
                            SELECT 'operator', n.nspname || '.' || o.oprname
                            FROM pg_catalog.pg_operator o
                            JOIN pg_catalog.pg_namespace n ON n.oid = o.oprnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'operator class', n.nspname || '.' || o.opcname
                            FROM pg_catalog.pg_opclass o
                            JOIN pg_catalog.pg_namespace n ON n.oid = o.opcnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'operator family', n.nspname || '.' || o.opfname
                            FROM pg_catalog.pg_opfamily o
                            JOIN pg_catalog.pg_namespace n ON n.oid = o.opfnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'collation', n.nspname || '.' || c.collname
                            FROM pg_catalog.pg_collation c
                            JOIN pg_catalog.pg_namespace n ON n.oid = c.collnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'conversion', n.nspname || '.' || c.conname
                            FROM pg_catalog.pg_conversion c
                            JOIN pg_catalog.pg_namespace n ON n.oid = c.connamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'text search configuration', n.nspname || '.' || c.cfgname
                            FROM pg_catalog.pg_ts_config c
                            JOIN pg_catalog.pg_namespace n ON n.oid = c.cfgnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'text search dictionary', n.nspname || '.' || d.dictname
                            FROM pg_catalog.pg_ts_dict d
                            JOIN pg_catalog.pg_namespace n ON n.oid = d.dictnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'text search parser', n.nspname || '.' || p.prsname
                            FROM pg_catalog.pg_ts_parser p
                            JOIN pg_catalog.pg_namespace n ON n.oid = p.prsnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'text search template', n.nspname || '.' || t.tmplname
                            FROM pg_catalog.pg_ts_template t
                            JOIN pg_catalog.pg_namespace n ON n.oid = t.tmplnamespace
                            WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
                            UNION ALL
                            SELECT 'language', l.lanname FROM pg_catalog.pg_language l
                            WHERE l.lanname NOT IN ('internal', 'c', 'sql', 'plpgsql')
                            UNION ALL
                            SELECT 'event trigger', e.evtname FROM pg_catalog.pg_event_trigger e
                            UNION ALL
                            SELECT 'foreign server', s.srvname FROM pg_catalog.pg_foreign_server s
                            UNION ALL
                            SELECT 'foreign data wrapper', f.fdwname FROM pg_catalog.pg_foreign_data_wrapper f
                            UNION ALL
                            SELECT 'publication', p.pubname FROM pg_catalog.pg_publication p
                            UNION ALL
                            SELECT 'large object', CAST(l.oid AS text) FROM pg_catalog.pg_largeobject_metadata l
                        ) objects LIMIT 1
                        """)) {
            if (result.next()) {
                throw new SQLException("Integration tests require a new, uninitialized test database; found "
                        + result.getString(1) + " " + result.getString(2));
            }
        }
    }

    static final class DatabaseLifecycleExtension implements BeforeAllCallback, AfterAllCallback {
        private static final ExtensionContext.Namespace NAMESPACE =
                ExtensionContext.Namespace.create(DatabaseLifecycleExtension.class);
        private static final ThreadLocal<ExtensionContext.Store> CURRENT_RUN = new ThreadLocal<>();

        @Override
        public void beforeAll(ExtensionContext context) {
            if (CURRENT_RUN.get() != null) {
                throw new IllegalStateException("A test database lifecycle is already active on this thread");
            }
            CURRENT_RUN.set(context.getRoot().getStore(NAMESPACE));
        }

        @Override
        public void afterAll(ExtensionContext context) {
            CURRENT_RUN.remove();
        }

        static ExtensionContext.Store currentRun() {
            ExtensionContext.Store store = CURRENT_RUN.get();
            if (store == null) {
                throw new IllegalStateException("Integration tests require a JUnit database lifecycle");
            }
            return store;
        }
    }

    static void migrateTestDatabase(Flyway flyway) {
        DatabaseBootstrap bootstrap = DatabaseLifecycleExtension.currentRun().getOrComputeIfAbsent(
                DatabaseBootstrap.class, ignored -> new DatabaseBootstrap(flyway), DatabaseBootstrap.class);
        if (bootstrap.flyway != flyway) {
            flyway.migrate();
        }
    }

    static final class DatabaseBootstrap {
        private final Flyway flyway;

        DatabaseBootstrap(Flyway flyway) {
            this.flyway = flyway;
            try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
                verifyUninitializedDatabase(connection);
            } catch (SQLException exception) {
                throw new IllegalStateException("Cannot verify the disposable test database before Flyway", exception);
            }
            flyway.migrate();
            try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
                verifyFreshDatabase(connection);
            } catch (SQLException exception) {
                throw new IllegalStateException("Cannot verify the disposable test database after Flyway", exception);
            }
        }
    }

    private boolean causeContainsMessage(Throwable throwable, String expected) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(expected)) {
                return true;
            }
        }
        return false;
    }

    public static final class DatabaseTargetInitializer
            implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext applicationContext) {
            TestDatabaseTarget.fromEnvironment();
            rejectUnsafeConfiguration(applicationContext.getEnvironment());
            applicationContext.addBeanFactoryPostProcessor(beanFactory ->
                    rejectAlternativeDatabaseBeans(beanFactory, applicationContext.getEnvironment()));
        }
    }

    static void rejectUnsafeConfiguration(Environment environment) {
        Binder binder = Binder.get(environment);
        if (binder.bind("spring.datasource.jndi-name", String.class).isBound()) {
            throw new IllegalStateException("JNDI datasources are not permitted in integration tests");
        }
        Map<String, String> jpaProperties = binder.bind(
                "spring.jpa.properties", Bindable.mapOf(String.class, String.class)).orElse(Map.of());
        for (String name : jpaProperties.keySet()) {
            String normalized = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
            if (!normalized.equals("hibernatejdbctimezone")) {
                throw new IllegalStateException("External JPA properties are not permitted: " + name);
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestDatabaseConfiguration {
        @Bean(destroyMethod = "close")
        @Primary
        GuardedDataSource testDatabaseDataSource() {
            TestDatabaseTarget target = TestDatabaseTarget.fromEnvironment();
            HikariDataSource pool = new HikariDataSource();
            pool.setJdbcUrl(target.url());
            pool.setUsername(target.username());
            pool.setPassword(target.password());
            return new GuardedDataSource(pool);
        }

        @Bean
        JdbcTemplate testDatabaseJdbcTemplate(GuardedDataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        Flyway testDatabaseFlyway(GuardedDataSource dataSource) {
            return Flyway.configure().dataSource(dataSource).load();
        }

        @Bean
        FlywayMigrationInitializer testDatabaseFlywayInitializer(Flyway testDatabaseFlyway) {
            return new FlywayMigrationInitializer(testDatabaseFlyway,
                    PaymentAcceptanceIntegrationTest::migrateTestDatabase);
        }
    }

    static void rejectAlternativeDatabaseBeans(ConfigurableListableBeanFactory beanFactory, Environment environment) {
        rejectUnsafeConfiguration(environment);
        requireOnlyBean(beanFactory, DataSource.class, "testDatabaseDataSource", "datasource");
        requireOnlyBean(beanFactory, JdbcTemplate.class, "testDatabaseJdbcTemplate", "JdbcTemplate");
        requireOnlyBean(beanFactory, Flyway.class, "testDatabaseFlyway", "Flyway");
        requireOnlyBean(beanFactory, FlywayMigrationInitializer.class,
                "testDatabaseFlywayInitializer", "Flyway initializer");
        rejectBeans(beanFactory, HibernatePropertiesCustomizer.class);
        rejectBeans(beanFactory, EntityManagerFactoryBuilderCustomizer.class);
        rejectBeans(beanFactory, PersistenceUnitManager.class);
        requireJpaBean(beanFactory, JpaVendorAdapter.class, "jpaVendorAdapter");
        requireJpaBean(beanFactory, EntityManagerFactoryBuilder.class, "entityManagerFactoryBuilder");
        requireJpaBean(beanFactory, EntityManagerFactory.class, "entityManagerFactory");
    }

    static void requireJpaBean(ConfigurableListableBeanFactory beanFactory, Class<?> type, String expected) {
        String[] names = beanFactory.getBeanNamesForType(type, true, false);
        if (names.length != 1 || !expected.equals(names[0])
                || !(beanFactory.getBeanDefinition(expected) instanceof AnnotatedBeanDefinition definition)
                || definition.getFactoryMethodMetadata() == null
                || !definition.getFactoryMethodMetadata().getDeclaringClassName()
                        .equals("org.springframework.boot.autoconfigure.orm.jpa.JpaBaseConfiguration")) {
            throw new IllegalStateException("Unexpected " + type.getSimpleName() + " beans: " + Arrays.toString(names));
        }
    }

    static void rejectBeans(ConfigurableListableBeanFactory beanFactory, Class<?> type) {
        String[] names = beanFactory.getBeanNamesForType(type, true, false);
        if (names.length != 0) {
            throw new IllegalStateException("Unexpected " + type.getSimpleName() + " beans: " + Arrays.toString(names));
        }
    }

    static void requireOnlyBean(ConfigurableListableBeanFactory beanFactory, Class<?> type,
                                String expected, String description) {
        String[] names = beanFactory.getBeanNamesForType(type, true, false);
        if (names.length != 1 || !expected.equals(names[0])) {
            throw new IllegalStateException("Unexpected " + description + " beans: " + Arrays.toString(names));
        }
        if (!(beanFactory.getBeanDefinition(expected) instanceof AnnotatedBeanDefinition definition)
                || definition.getFactoryMethodMetadata() == null
                || !TestDatabaseConfiguration.class.getName()
                        .equals(definition.getFactoryMethodMetadata().getDeclaringClassName())) {
            throw new IllegalStateException("Unexpected " + description + " bean definition: " + expected);
        }
    }

    static void verifyConnection(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT current_database(), current_user")) {
            if (!resultSet.next()
                    || !TestDatabaseTarget.DATABASE_NAME.equals(resultSet.getString(1))
                    || !TestDatabaseTarget.DATABASE_USER.equals(resultSet.getString(2))) {
                throw new SQLException("Refusing database operation: connected database and user must be "
                        + TestDatabaseTarget.DATABASE_NAME + " and " + TestDatabaseTarget.DATABASE_USER);
            }
        }
    }

    static final class GuardedDataSource extends DelegatingDataSource implements AutoCloseable {
        private final HikariDataSource pool;

        GuardedDataSource(HikariDataSource delegate) {
            super(delegate);
            this.pool = delegate;
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection connection = super.getConnection();
            try {
                verifyConnection(connection);
                return connection;
            } catch (SQLException | RuntimeException exception) {
                try {
                    connection.close();
                } catch (SQLException closeException) {
                    exception.addSuppressed(closeException);
                }
                throw exception;
            }
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            throw new SQLException("Per-connection credentials are not permitted in integration tests");
        }

        @Override
        public <T> T unwrap(Class<T> type) throws SQLException {
            if (type.isInstance(this)) {
                return type.cast(this);
            }
            throw new SQLException("Unwrapping the guarded test datasource is not permitted");
        }

        @Override
        public boolean isWrapperFor(Class<?> type) {
            return type.isInstance(this);
        }

        @Override
        public void close() {
            pool.close();
        }
    }

    static record TestDatabaseTarget(String url, String username, String password) {
        static final String DATABASE_NAME = "payment_ledger_v6_test";
        static final String DATABASE_USER = "payment_ledger_test";

        static TestDatabaseTarget fromEnvironment() {
            return parse(
                    System.getenv("PAYMENT_LEDGER_TEST_DATABASE_URL"),
                    System.getenv("PAYMENT_LEDGER_TEST_DATABASE_USERNAME"),
                    System.getenv("PAYMENT_LEDGER_TEST_DATABASE_PASSWORD"));
        }

        static TestDatabaseTarget parse(String url, String username, String password) {
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("PAYMENT_LEDGER_TEST_DATABASE_URL is required");
            }
            if (!url.startsWith("jdbc:postgresql://")) {
                throw new IllegalArgumentException(
                        "Test database URL must use jdbc:postgresql://host:port/payment_ledger_v6_test");
            }

            URI uri;
            try {
                uri = URI.create(url.substring("jdbc:".length()));
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("Test database URL is malformed", exception);
            }
            if (!"postgresql".equals(uri.getScheme())
                    || uri.getHost() == null
                    || !("/" + DATABASE_NAME).equals(uri.getRawPath())
                    || uri.getRawUserInfo() != null
                    || containsCredentialParameter(uri.getRawQuery())
                    || uri.getFragment() != null) {
                throw new IllegalArgumentException(
                        "Test database URL must target only " + DATABASE_NAME + " without embedded credentials");
            }
            if (!DATABASE_USER.equals(username)) {
                throw new IllegalArgumentException(
                        "PAYMENT_LEDGER_TEST_DATABASE_USERNAME must be " + DATABASE_USER);
            }

            return new TestDatabaseTarget(url, username, password);
        }

        private static boolean containsCredentialParameter(String query) {
            if (query == null) {
                return false;
            }
            for (String parameter : query.split("&")) {
                int separator = parameter.indexOf('=');
                String rawName = separator < 0 ? parameter : parameter.substring(0, separator);
                String name = URLDecoder.decode(rawName, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                if ("user".equals(name) || "password".equals(name)) {
                    return true;
                }
            }
            return false;
        }

    }
}
