package com.portfolio.ledger.account;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.portfolio.ledger.audit.AuditService;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.exception.ForbiddenException;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OpeningBalanceTransactionTest {
    @Mock UserRepository users;
    @Mock AccountRepository accounts;
    @Mock GeneralLedgerAccountRepository generalLedgerAccounts;
    @Mock JournalTransactionRepository journals;
    @Mock LedgerEntryRepository entries;
    @Mock TransferRepository transfers;
    @Mock IdempotencyRecordRepository idempotencyRecords;
    @Mock AuditService auditService;
    @Mock User actor;
    @Mock AccountRepository.LockedOpeningBalance locked;
    @Captor ArgumentCaptor<List<LedgerEntry>> entryCaptor;

    final UUID actorId = UUID.randomUUID();
    final UUID accountId = UUID.randomUUID();
    final ObjectMapper objectMapper = new ObjectMapper();
    final Clock clock = mock(Clock.class);
    final Instant now = Instant.parse("2026-01-01T00:00:00Z");
    JournalPostingService postingService;
    OpeningBalanceTransaction transaction;
    Account account;
    GeneralLedgerAccount equity;

    @BeforeEach
    void setUp() {
        postingService = spy(new JournalPostingService());
        transaction = new OpeningBalanceTransaction(users, accounts, generalLedgerAccounts, journals, entries,
                transfers, postingService, idempotencyRecords, auditService, objectMapper, new ReplayExpiry(clock));
        lenient().when(clock.instant()).thenReturn(now);
        account = new Account("ACC1001", actor, "JPY");
        ReflectionTestUtils.setField(account, "id", accountId);
        equity = new GeneralLedgerAccount("OPENING_BALANCE_EQUITY_JPY",
                "Opening Balance Equity (JPY)", GeneralLedgerAccountType.EQUITY, "JPY");
        ReflectionTestUtils.setField(equity, "id", UUID.randomUUID());
        lenient().when(users.findById(actorId)).thenReturn(Optional.of(actor));
        lenient().when(actor.getRole()).thenReturn(UserRole.ADMIN);
        lenient().when(idempotencyRecords.saveAndFlush(any(IdempotencyRecord.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        lenient().when(accounts.findOpeningBalanceForUpdate(accountId)).thenReturn(Optional.of(locked));
        lenient().when(locked.getZeroBalance()).thenReturn(true);
        lenient().when(accounts.findById(accountId)).thenReturn(Optional.of(account));
        lenient().when(generalLedgerAccounts.findByAccountCodeForUpdate("OPENING_BALANCE_EQUITY_JPY"))
                .thenReturn(Optional.of(equity));
        lenient().when(journals.saveAndFlush(any(JournalTransaction.class))).thenAnswer(invocation -> {
            JournalTransaction journal = invocation.getArgument(0);
            ReflectionTestUtils.setField(journal, "id", UUID.randomUUID());
            return journal;
        });
    }

    @Test
    void postsOneBalancedJournalAndCompletesTheReservation() {
        var result = execute();

        assertEquals(201, result.statusCode());
        assertEquals(accountId, result.body().accountId());
        assertEquals("JPY", result.body().currency());
        assertEquals(new BigDecimal("12.5000"), result.body().amount());
        assertEquals(new BigDecimal("12.5000"), account.getBalance());
        verify(generalLedgerAccounts).insertOpeningEquityIfAbsent(
                "OPENING_BALANCE_EQUITY_JPY", "Opening Balance Equity (JPY)", "JPY");
        verify(generalLedgerAccounts).findByAccountCodeForUpdate("OPENING_BALANCE_EQUITY_JPY");
        verify(entries).saveAll(entryCaptor.capture());
        List<LedgerEntry> saved = entryCaptor.getValue();
        assertEquals(2, saved.size());
        LedgerEntry debit = saved.get(0);
        LedgerEntry credit = saved.get(1);
        assertEquals(LedgerEntryType.DEBIT, debit.getEntryType());
        assertSame(equity, debit.getGeneralLedgerAccount());
        assertNull(debit.getAccount());
        assertEquals(LedgerEntryType.CREDIT, credit.getEntryType());
        assertSame(account, credit.getAccount());
        assertNull(credit.getGeneralLedgerAccount());
        assertNull(debit.getTransfer());
        assertNull(credit.getTransfer());
        assertEquals(debit.getAmount(), credit.getAmount());
        assertEquals("JPY", debit.getCurrency());
        assertEquals("JPY", credit.getCurrency());
        assertSame(debit.getJournalTransaction(), credit.getJournalTransaction());
        assertEquals(JournalTransactionType.OPENING_BALANCE, debit.getJournalTransaction().getTransactionType());
        assertSame(account, debit.getJournalTransaction().getOpeningBalanceAccount());
        verify(postingService).validate(debit.getJournalTransaction(), saved);
        ArgumentCaptor<IdempotencyRecord> recordCaptor = ArgumentCaptor.forClass(IdempotencyRecord.class);
        verify(idempotencyRecords).save(recordCaptor.capture());
        assertEquals(IdempotencyStatus.COMPLETED, recordCaptor.getValue().getStatus());
        assertEquals(result.body().journalTransactionId().toString(),
                recordCaptor.getValue().getResponseBody().get("journalTransactionId").asText());
        verify(auditService).record(eq(actor), eq("OPENING_BALANCE_POSTED"), eq("ACCOUNT"),
                eq(accountId.toString()), any());
    }

    @Test
    void invalidBalanceNeverHydratesTheAccount() {
        when(locked.getInvalidBalance()).thenReturn(true);
        assertThrows(ConflictException.class, this::execute);
        verify(accounts, never()).findById(any());
        verify(journals, never()).saveAndFlush(any());
    }

    @Test
    void nonzeroOrInactiveAccountsAreRejected() {
        when(locked.getZeroBalance()).thenReturn(false);
        assertThrows(ConflictException.class, this::execute);
        when(locked.getZeroBalance()).thenReturn(true);
        ReflectionTestUtils.setField(account, "status", AccountStatus.CLOSED);
        assertThrows(ConflictException.class, this::execute);
        verify(journals, never()).saveAndFlush(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"opening", "ledger", "transfer"})
    void historyPreventsOpening(String history) {
        switch (history) {
            case "opening" -> when(journals.existsByOpeningBalanceAccount_Id(accountId)).thenReturn(true);
            case "ledger" -> when(entries.existsByAccountId(accountId)).thenReturn(true);
            case "transfer" -> when(transfers.existsBySourceAccount_IdOrDestinationAccount_Id(accountId, accountId))
                    .thenReturn(true);
            default -> throw new IllegalArgumentException(history);
        }
        assertThrows(ConflictException.class, this::execute);
        verify(generalLedgerAccounts, never()).insertOpeningEquityIfAbsent(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"currency", "type", "inactive"})
    void incorrectEquityMetadataIsRejected(String invalid) {
        switch (invalid) {
            case "currency" -> ReflectionTestUtils.setField(equity, "currency", "USD");
            case "type" -> ReflectionTestUtils.setField(equity, "accountType", null);
            case "inactive" -> ReflectionTestUtils.setField(equity, "active", false);
            default -> throw new IllegalArgumentException(invalid);
        }
        assertThrows(ConflictException.class, this::execute);
        verify(journals, never()).saveAndFlush(any());
    }

    @Test
    void postingFailureDoesNotCompleteReservationOrWriteAudit() {
        doThrow(new IllegalArgumentException("invalid journal")).when(postingService).validate(any(), any());
        assertThrows(IllegalArgumentException.class, this::execute);
        verify(entries, never()).saveAll(any());
        verify(idempotencyRecords, never()).save(any());
        verify(auditService, never()).record(any(), any(), any(), any(), any());
        assertEquals(new BigDecimal("0.0000"), account.getBalance());
    }

    @Test
    void onlyTheNamedUniqueReservationConflictCanTriggerReplay() {
        var unique = new DataIntegrityViolationException("duplicate",
                postgresError("23505", "uq_idempotency_scope"));
        when(idempotencyRecords.saveAndFlush(any(IdempotencyRecord.class))).thenThrow(unique);
        assertThrows(OpeningBalanceTransaction.ReservationConflict.class, this::execute);

        var unrelated = new DataIntegrityViolationException("duplicate",
                postgresError("23505", "another_constraint"));
        doThrow(unrelated).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertSame(unrelated, assertThrows(DataIntegrityViolationException.class, this::execute));

        var wrongState = new DataIntegrityViolationException("other",
                postgresError("23514", "uq_idempotency_scope"));
        doThrow(wrongState).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertSame(wrongState, assertThrows(DataIntegrityViolationException.class, this::execute));

        var missingMetadata = new DataIntegrityViolationException("other",
                postgresError("23505", null));
        doThrow(missingMetadata).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertSame(missingMetadata, assertThrows(DataIntegrityViolationException.class, this::execute));

        var noServerError = new DataIntegrityViolationException("other",
                new PSQLException("no server metadata", PSQLState.UNIQUE_VIOLATION));
        doThrow(noServerError).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertSame(noServerError, assertThrows(DataIntegrityViolationException.class, this::execute));

        var nestedSql = new SQLException("batch wrapper");
        nestedSql.setNextException(postgresError("23505", "uq_idempotency_scope"));
        var nested = new DataIntegrityViolationException("batch", new RuntimeException(nestedSql));
        doThrow(nested).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertThrows(OpeningBalanceTransaction.ReservationConflict.class, this::execute);

        var mixedSql = postgresError("23505", "another_constraint");
        mixedSql.setNextException(postgresError("23505", "uq_idempotency_scope"));
        var mixed = new DataIntegrityViolationException("multiple failures", mixedSql);
        doThrow(mixed).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertSame(mixed, assertThrows(DataIntegrityViolationException.class, this::execute));
    }

    @Test
    void traversesCausesOfNextExceptionsAndMultipleNestedLevels() {
        var root = new SQLException("outer");
        var next = new SQLException("next", new RuntimeException("wrapper",
                new SQLException("nested", new RuntimeException("deeper",
                        postgresError("23505", "uq_idempotency_scope")))));
        root.setNextException(next);
        var failure = new DataIntegrityViolationException("duplicate", root);
        doThrow(failure).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertThrows(OpeningBalanceTransaction.ReservationConflict.class, this::execute);

        var unrelatedRoot = new SQLException("outer");
        unrelatedRoot.setNextException(new SQLException("next",
                postgresError("23505", "another_constraint")));
        var unrelated = new DataIntegrityViolationException("duplicate", unrelatedRoot);
        doThrow(unrelated).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertSame(unrelated, assertThrows(DataIntegrityViolationException.class, this::execute));

        var mixedRoot = postgresError("23505", "uq_idempotency_scope");
        mixedRoot.setNextException(new SQLException("next", postgresError("23505", "another_constraint")));
        var mixed = new DataIntegrityViolationException("mixed", mixedRoot);
        doThrow(mixed).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertSame(mixed, assertThrows(DataIntegrityViolationException.class, this::execute));
    }

    @Test
    void exceptionTraversalHandlesCyclesAndNonPostgresErrors() {
        var first = new SQLException("first");
        var second = new SQLException("second");
        first.setNextException(second);
        second.setNextException(first);
        var failure = new DataIntegrityViolationException("cycle", first);
        doThrow(failure).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> assertSame(failure, assertThrows(DataIntegrityViolationException.class, this::execute)));

        var nonPostgres = new DataIntegrityViolationException("non-Postgres",
                new SQLException("unique violation without metadata", "23505"));
        doThrow(nonPostgres).when(idempotencyRecords).saveAndFlush(any(IdempotencyRecord.class));
        assertSame(nonPostgres, assertThrows(DataIntegrityViolationException.class, this::execute));
    }

    @Test
    void replayRequiresMatchingCompletedUnexpiredRecord() throws Exception {
        var body = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, UUID.randomUUID(), new BigDecimal("12.5000"), "JPY", new BigDecimal("12.5000"));
        var record = replaySnapshot("COMPLETED", objectMapper.writeValueAsString(body));
        authoritative(body);
        assertEquals(body, replay(body.amount(), "hash").body());
        assertThrows(ConflictException.class, () -> replay(body.amount(), "other-hash"));
        when(record.getExpiresAtEpoch()).thenReturn(BigDecimal.valueOf(now.getEpochSecond()));
        assertThrows(ConflictException.class, () -> replay(body.amount(), "hash"));
    }

    @ParameterizedTest
    @CsvSource({"INR,999999999999999.9999", "INR,25.0000", "USD,123.4500", "USD,0.0001"})
    void replayPreservesMoneyAcrossStoredJsonRoundTrip(String currency, String amountText) throws Exception {
        BigDecimal amount = new BigDecimal(amountText);
        var original = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, UUID.randomUUID(), amount, currency, amount);
        String storedJson = objectMapper.writeValueAsString(objectMapper.valueToTree(original));
        replaySnapshot("COMPLETED", storedJson);
        authoritative(original);

        var replay = replay(amount, "hash");
        assertEquals(201, replay.statusCode());
        assertEquals(0, amount.compareTo(replay.body().amount()));
        assertEquals(0, amount.compareTo(replay.body().balance()));
        assertEquals(original, replay.body());
        assertEquals(objectMapper.writeValueAsString(original), objectMapper.writeValueAsString(replay.body()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"accountId", "journalTransactionId", "amount", "currency", "balance"})
    void replayRejectsMissingOrNullResponseFields(String field) throws Exception {
        var original = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, UUID.randomUUID(), new BigDecimal("12.5000"), "INR", new BigDecimal("12.5000"));
        ObjectNode json = objectMapper.valueToTree(original);
        json.remove(field);
        var record = replaySnapshot("COMPLETED", objectMapper.writeValueAsString(json));
        assertThrows(IllegalStateException.class, () -> replay(new BigDecimal("12.5000"), "hash"));

        json.putNull(field);
        when(record.getResponseJson()).thenReturn(objectMapper.writeValueAsString(json));
        assertThrows(IllegalStateException.class, () -> replay(new BigDecimal("12.5000"), "hash"));
    }

    @Test
    void replayRejectsMalformedJsonAndInvalidIdentifiersOrCurrency() throws Exception {
        var original = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, UUID.randomUUID(), new BigDecimal("12.5000"), "USD", new BigDecimal("12.5000"));
        ObjectNode json = objectMapper.valueToTree(original);
        var record = replaySnapshot("COMPLETED", "{");
        assertThrows(IllegalStateException.class, () -> replay(new BigDecimal("12.5000"), "hash"));

        json.put("accountId", "not-a-uuid");
        when(record.getResponseJson()).thenReturn(objectMapper.writeValueAsString(json));
        assertThrows(IllegalStateException.class, () -> replay(new BigDecimal("12.5000"), "hash"));

        json.put("accountId", accountId.toString());
        json.put("journalTransactionId", "not-a-uuid");
        when(record.getResponseJson()).thenReturn(objectMapper.writeValueAsString(json));
        assertThrows(IllegalStateException.class, () -> replay(new BigDecimal("12.5000"), "hash"));

        json.put("journalTransactionId", original.journalTransactionId().toString());
        json.put("currency", "usd");
        when(record.getResponseJson()).thenReturn(objectMapper.writeValueAsString(json));
        assertThrows(IllegalStateException.class, () -> replay(new BigDecimal("12.5000"), "hash"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"negative", "zero", "balance", "currency", "large"})
    void replayRejectsSemanticallyInvalidAmountsAndCurrency(String invalid) throws Exception {
        var original = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, UUID.randomUUID(), new BigDecimal("12.5000"), "INR", new BigDecimal("12.5000"));
        ObjectNode json = objectMapper.valueToTree(original);
        switch (invalid) {
            case "negative" -> {
                json.put("amount", new BigDecimal("-12.5000"));
                json.put("balance", new BigDecimal("-12.5000"));
            }
            case "zero" -> {
                json.put("amount", BigDecimal.ZERO);
                json.put("balance", BigDecimal.ZERO);
            }
            case "balance" -> json.put("balance", new BigDecimal("10.0000"));
            case "currency" -> json.put("currency", "US");
            case "large" -> {
                json.put("amount", new BigDecimal("1000000000000000.0000"));
                json.put("balance", new BigDecimal("1000000000000000.0000"));
            }
            default -> throw new IllegalArgumentException(invalid);
        }
        replaySnapshot("COMPLETED", objectMapper.writeValueAsString(json));
        assertThrows(IllegalStateException.class, () -> replay(new BigDecimal("12.5000"), "hash"));
    }

    @Test
    void replayRejectsUnexpectedStoredHttpStatus() throws Exception {
        var body = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, UUID.randomUUID(), BigDecimal.ONE, "INR", BigDecimal.ONE);
        var record = replaySnapshot("COMPLETED", objectMapper.writeValueAsString(body));
        when(record.getResponseStatusCode()).thenReturn(200);
        assertThrows(IllegalStateException.class, () -> replay(BigDecimal.ONE, "hash"));
    }

    @Test
    void rejectsDemotedActorBeforeCreatingReservation() {
        when(actor.getRole()).thenReturn(UserRole.CUSTOMER);
        assertThrows(ForbiddenException.class, this::execute);
        verify(idempotencyRecords, never()).saveAndFlush(any());
    }

    @Test
    void replayDoesNotTreatAnInProgressReservationAsSuccess() {
        replaySnapshot("IN_PROGRESS", null);
        assertThrows(ConflictException.class, () -> replay(BigDecimal.ONE, "hash"));
    }

    @Test
    void rejectsRecordThatExpiresWhileReplayLookupIsRunning() {
        var record = mock(IdempotencyRecordRepository.ReplaySnapshot.class);
        when(record.getExpiresAtEpoch()).thenReturn(BigDecimal.valueOf(now.plusSeconds(60).getEpochSecond()));
        var current = new AtomicReference<>(now);
        when(clock.instant()).thenAnswer(invocation -> current.get());
        when(idempotencyRecords.findReplaySnapshot(eq(actorId), eq("CREATE_OPENING_BALANCE"), eq("key")))
                .thenAnswer(invocation -> {
                    current.set(now.plusSeconds(60).plusNanos(1));
                    return Optional.of(record);
                });
        assertEquals("IDEMPOTENCY_RECORD_EXPIRED",
                assertThrows(ConflictException.class, () -> replay(BigDecimal.ONE, "hash")).getCode());
        verify(record, never()).getResponseJson();
    }

    private IdempotencyRecordRepository.ReplaySnapshot replaySnapshot(String status, String responseJson) {
        var record = mock(IdempotencyRecordRepository.ReplaySnapshot.class);
        lenient().when(record.getExpiresAtEpoch()).thenReturn(BigDecimal.valueOf(now.plusSeconds(60).getEpochSecond()));
        lenient().when(record.getRequestHash()).thenReturn("hash");
        lenient().when(record.getStatus()).thenReturn(status);
        lenient().when(record.getResponseStatusCode()).thenReturn(201);
        lenient().when(record.getResponseJson()).thenReturn(responseJson);
        when(idempotencyRecords.findReplaySnapshot(eq(actorId), eq("CREATE_OPENING_BALANCE"), eq("key")))
                .thenReturn(Optional.of(record));
        return record;
    }

    @ParameterizedTest
    @ValueSource(strings = {"account", "amount", "currency", "journal", "actor", "entry-amount"})
    void replayRejectsAValidButMismatchedOperation(String field) throws Exception {
        var body = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, UUID.randomUUID(), new BigDecimal("12.5000"), "JPY", new BigDecimal("12.5000"));
        authoritative(body);
        ObjectNode json = objectMapper.valueToTree(body);
        switch (field) {
            case "account" -> json.put("accountId", UUID.randomUUID().toString());
            case "amount" -> {
                json.put("amount", new BigDecimal("13.0000"));
                json.put("balance", new BigDecimal("13.0000"));
            }
            case "currency" -> json.put("currency", "USD");
            case "journal" -> json.put("journalTransactionId", UUID.randomUUID().toString());
            case "actor" -> when(actor.getId()).thenReturn(UUID.randomUUID());
            case "entry-amount" -> when(entries.findAllByJournalTransaction_IdOrderByCreatedAtAsc(
                    body.journalTransactionId())).thenReturn(List.of());
            default -> throw new IllegalArgumentException(field);
        }
        replaySnapshot("COMPLETED", objectMapper.writeValueAsString(json));
        assertThrows(IllegalStateException.class, () -> replay(body.amount(), "hash"));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void checksExpiryAgainAtFinalReplayDecision(long secondsAfterExpiry) throws Exception {
        var body = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, UUID.randomUUID(), new BigDecimal("12.5000"), "JPY", new BigDecimal("12.5000"));
        replaySnapshot("COMPLETED", objectMapper.writeValueAsString(body));
        authoritative(body);
        when(clock.instant()).thenReturn(now, now.plusSeconds(60 + secondsAfterExpiry));
        if (secondsAfterExpiry < 0) {
            assertEquals(body, replay(body.amount(), "hash").body());
        } else {
            assertEquals("IDEMPOTENCY_RECORD_EXPIRED",
                    assertThrows(ConflictException.class, () -> replay(body.amount(), "hash")).getCode());
        }
    }

    private OpeningBalanceService.OpeningBalanceResult replay(BigDecimal amount, String hash) {
        return transaction.replay(actorId, accountId, "key", amount, hash);
    }

    private void authoritative(OpeningBalanceService.OpeningBalanceResponse body) {
        ReflectionTestUtils.setField(account, "currency", body.currency());
        lenient().when(actor.getId()).thenReturn(actorId);
        JournalTransaction journal = new JournalTransaction("OPENING-BALANCE-" + accountId,
                JournalTransactionType.OPENING_BALANCE, "opening", body.currency(), actor, account);
        ReflectionTestUtils.setField(journal, "id", body.journalTransactionId());
        LedgerEntry credit = new LedgerEntry(journal, null, account, null, LedgerEntryType.CREDIT,
                body.amount(), body.currency());
        lenient().when(journals.findById(body.journalTransactionId())).thenReturn(Optional.of(journal));
        lenient().when(entries.findAllByJournalTransaction_IdOrderByCreatedAtAsc(body.journalTransactionId()))
                .thenReturn(List.of(credit));
    }

    private PSQLException postgresError(String sqlState, String constraint) {
        String fields = "SERROR\0C" + sqlState + "\0Mlocalized message\0"
                + (constraint == null ? "" : "n" + constraint + "\0") + "\0";
        return new PSQLException(new ServerErrorMessage(fields));
    }

    private OpeningBalanceService.OpeningBalanceResult execute() {
        return transaction.execute(actorId, accountId, "key", new BigDecimal("12.50"), "hash");
    }
}
