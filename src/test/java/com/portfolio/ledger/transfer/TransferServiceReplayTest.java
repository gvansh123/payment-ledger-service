package com.portfolio.ledger.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.portfolio.ledger.account.Account;
import com.portfolio.ledger.account.AccountRepository;
import com.portfolio.ledger.audit.AuditService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.ConflictException;
import com.portfolio.ledger.idempotency.IdempotencyRecord;
import com.portfolio.ledger.idempotency.IdempotencyRecordRepository;
import com.portfolio.ledger.idempotency.RequestFingerprint;
import com.portfolio.ledger.idempotency.ReplayExpiry;
import com.portfolio.ledger.ledger.JournalPostingService;
import com.portfolio.ledger.ledger.JournalTransaction;
import com.portfolio.ledger.ledger.JournalTransactionRepository;
import com.portfolio.ledger.ledger.JournalTransactionType;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.ledger.LedgerEntryType;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TransferServiceReplayTest {
    private final TransferTransaction transaction = mock(TransferTransaction.class);
    private final IdempotencyRecordRepository records = mock(IdempotencyRecordRepository.class);
    private final IdempotencyRecordRepository.ReplaySnapshot snapshot =
            mock(IdempotencyRecordRepository.ReplaySnapshot.class);
    private final RequestFingerprint fingerprint = new RequestFingerprint();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final Clock clock = mock(Clock.class);
    private final TransferService service = new TransferService(transaction, records, fingerprint, mapper,
            new ReplayExpiry(clock));
    private final UUID transferId = UUID.randomUUID();
    private final UUID sourceId = UUID.randomUUID();
    private final UUID destinationId = UUID.randomUUID();
    private final UserPrincipal user =
            new UserPrincipal(UUID.randomUUID(), "owner@example.test", "hash", UserRole.CUSTOMER);
    private final DataIntegrityViolationException failure = new DataIntegrityViolationException(
            "duplicate", postgresError("23505", "uq_idempotency_scope"));

    @BeforeEach
    void setUp() {
        when(transaction.execute(eq(user), eq("key"), any())).thenThrow(failure);
        when(records.findReplaySnapshot(eq(user.id()), eq("CREATE_TRANSFER"), eq("key")))
                .thenReturn(Optional.of(snapshot));
        when(clock.instant()).thenReturn(NOW);
        when(snapshot.getExpiresAtEpoch()).thenReturn(BigDecimal.valueOf(NOW.plusSeconds(60).getEpochSecond()));
    }

    @ParameterizedTest
    @CsvSource({"INR,999999999999999.9999", "INR,12.5000", "USD,0.0001", "USD,123.4500"})
    void replaysExactAmountFromStoredJson(String currency, String amountText) throws Exception {
        BigDecimal amount = new BigDecimal(amountText);
        TransferRequest request = new TransferRequest("ACC1", "ACC2", amount, currency);
        TransferResponse original = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                amount, currency, TransferStatus.SUCCESS, Instant.parse("2026-01-01T00:00:00Z"));
        String storedJson = mapper.writeValueAsString(mapper.valueToTree(original));
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(storedJson);
        authoritative(original);

        TransferService.TransferResult replay = service.create(user, "key", request);

        assertEquals(201, replay.statusCode());
        assertEquals(0, amount.compareTo(replay.body().amount()));
        assertEquals(new TransferResponse(original.id(), original.referenceId(), original.sourceAccountId(),
                original.destinationAccountId(), replay.body().amount(), original.currency(), original.status(),
                original.createdAt()), replay.body());
    }

    @Test
    void differentPayloadRemainsAConflict() {
        TransferRequest request = request(new BigDecimal("12.5000"));
        when(snapshot.getRequestHash()).thenReturn("different");
        assertThrows(ConflictException.class, () -> service.create(user, "key", request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"IN_PROGRESS", "FAILED"})
    void nonCompletedReservationsRemainConflicts(String status) {
        TransferRequest request = request(new BigDecimal("12.5000"));
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn(status);
        ConflictException failure = assertThrows(ConflictException.class, () -> service.create(user, "key", request));
        assertEquals(status.equals("IN_PROGRESS") ? "REQUEST_ALREADY_IN_PROGRESS" : "IDEMPOTENT_REQUEST_FAILED",
                failure.getCode());
    }

    @Test
    void malformedStoredResponseFailsInsteadOfReturningSuccess() {
        TransferRequest request = request(new BigDecimal("12.5000"));
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn("{");
        assertThrows(IllegalStateException.class, () -> service.create(user, "key", request));
        when(snapshot.getResponseJson()).thenReturn("{\"amount\":12.5000}");
        assertThrows(IllegalStateException.class, () -> service.create(user, "key", request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"negative", "zero", "failed", "reversed", "currency", "blank-source",
            "same-accounts", "blank-reference", "different-amount", "different-currency", "invalid-uuid"})
    void rejectsSemanticallyInvalidStoredResponses(String invalid) throws Exception {
        BigDecimal requestedAmount = switch (invalid) {
            case "negative" -> new BigDecimal("-12.5000");
            case "zero" -> BigDecimal.ZERO;
            default -> new BigDecimal("12.5000");
        };
        String requestedCurrency = invalid.equals("currency") ? "US" : "INR";
        TransferRequest request = new TransferRequest("ACC1", "ACC2", requestedAmount, requestedCurrency);
        TransferResponse original = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                request.amount(), requestedCurrency, TransferStatus.SUCCESS, Instant.parse("2026-01-01T00:00:00Z"));
        ObjectNode json = mapper.valueToTree(original);
        switch (invalid) {
            case "negative" -> json.put("amount", new BigDecimal("-12.5000"));
            case "zero" -> json.put("amount", BigDecimal.ZERO);
            case "failed" -> json.put("status", "FAILED");
            case "reversed" -> json.put("status", "REVERSED");
            case "currency" -> json.put("currency", "US");
            case "blank-source" -> json.put("sourceAccountId", " ");
            case "same-accounts" -> json.put("destinationAccountId", "ACC1");
            case "blank-reference" -> json.put("referenceId", " ");
            case "different-amount" -> json.put("amount", new BigDecimal("13.0000"));
            case "different-currency" -> json.put("currency", "USD");
            case "invalid-uuid" -> json.put("id", "invalid-uuid");
            default -> throw new IllegalArgumentException(invalid);
        }
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(json));

        assertThrows(IllegalStateException.class, () -> service.create(user, "key", request));
    }

    @Test
    void rejectsUnexpectedStoredHttpStatus() throws Exception {
        TransferRequest request = request(BigDecimal.ONE);
        TransferResponse body = new TransferResponse(UUID.randomUUID(), "TRF-example", "ACC1", "ACC2",
                request.amount(), "INR", TransferStatus.SUCCESS, Instant.parse("2026-01-01T00:00:00Z"));
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(200);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(body));
        assertThrows(IllegalStateException.class, () -> service.create(user, "key", request));
    }

    @Test
    void rejectsRecordAlreadyExpiredAtLookup() {
        when(snapshot.getExpiresAtEpoch()).thenReturn(BigDecimal.valueOf(NOW.getEpochSecond()));
        ConflictException expired = assertThrows(ConflictException.class,
                () -> service.create(user, "key", request(BigDecimal.ONE)));
        assertEquals("IDEMPOTENCY_RECORD_EXPIRED", expired.getCode());
        verify(snapshot, never()).getResponseJson();
    }

    @Test
    void rejectsRecordThatExpiresWhileReplayLookupIsRunning() {
        Instant expiry = NOW.plusSeconds(60);
        var current = new AtomicReference<>(NOW);
        when(clock.instant()).thenAnswer(invocation -> current.get());
        when(records.findReplaySnapshot(eq(user.id()), eq("CREATE_TRANSFER"), eq("key")))
                .thenAnswer(invocation -> {
                    current.set(expiry.plusNanos(1));
                    return Optional.of(snapshot);
                });
        assertEquals("IDEMPOTENCY_RECORD_EXPIRED",
                assertThrows(ConflictException.class, () -> service.create(user, "key", request(BigDecimal.ONE)))
                        .getCode());
        verify(snapshot, never()).getResponseJson();
    }

    @Test
    void reservationFailureStillPropagatesWhenNoReservationExists() {
        when(records.findReplaySnapshot(eq(user.id()), eq("CREATE_TRANSFER"), eq("key")))
                .thenReturn(Optional.empty());
        assertSame(failure, assertThrows(DataIntegrityViolationException.class,
                () -> service.create(user, "key", request(BigDecimal.ONE))));
    }

    @Test
    void unrelatedAndUnidentifiedIntegrityFailuresNeverTriggerReplay() {
        var unrelated = new DataIntegrityViolationException("duplicate",
                postgresError("23505", "another_constraint"));
        var missingMetadata = new DataIntegrityViolationException("duplicate",
                postgresError("23505", null));
        var otherState = new DataIntegrityViolationException("check",
                postgresError("23514", "uq_idempotency_scope"));
        for (var exception : new DataIntegrityViolationException[] {unrelated, missingMetadata, otherState}) {
            doThrow(exception).when(transaction).execute(eq(user), eq("key"), any());
            assertSame(exception, assertThrows(DataIntegrityViolationException.class,
                    () -> service.create(user, "key", request(BigDecimal.ONE))));
        }
        verify(records, never()).findReplaySnapshot(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "destination", "amount", "currency", "id", "reference", "initiator",
            "created-at", "missing-persisted-time"})
    void rejectsResponseNotBoundToThePersistedTransfer(String field) throws Exception {
        TransferRequest request = request(new BigDecimal("12.5000"));
        TransferResponse original = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                request.amount(), "INR", TransferStatus.SUCCESS, NOW);
        authoritative(original);
        ObjectNode json = mapper.valueToTree(original);
        switch (field) {
            case "source" -> json.put("sourceAccountId", "OTHER1");
            case "destination" -> json.put("destinationAccountId", "OTHER2");
            case "amount" -> json.put("amount", new BigDecimal("13.0000"));
            case "currency" -> json.put("currency", "USD");
            case "id" -> json.put("id", UUID.randomUUID().toString());
            case "reference" -> json.put("referenceId", "TRF-other");
            case "initiator" -> when(snapshot.getInitiatedBy()).thenReturn(UUID.randomUUID());
            case "created-at" -> json.put("createdAt", "2026-01-02T00:00:00Z");
            case "missing-persisted-time" -> when(snapshot.getTransferCreatedAtEpoch()).thenReturn(null);
            default -> throw new IllegalArgumentException(field);
        }
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(json));
        assertThrows(IllegalStateException.class, () -> service.create(user, "key", request));
    }

    @ParameterizedTest
    @CsvSource({
            "2026-01-01T00:00:00.123456789Z,1767225600.123456",
            "2026-01-01T00:00:00.123456789Z,1767225600.123457",
            "2025-12-31T23:59:59.999999800Z,1767225600.000000",
            "1969-12-31T23:59:59.999999800Z,0.000000"
    })
    void acceptsPersistedTimestampAtDatabasePrecision(String timestamp, String databaseEpoch) throws Exception {
        TransferRequest request = request(BigDecimal.ONE);
        TransferResponse body = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                request.amount(), "INR", TransferStatus.SUCCESS, Instant.parse(timestamp));
        authoritative(body);
        when(snapshot.getTransferCreatedAtEpoch()).thenReturn(new BigDecimal(databaseEpoch));
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(body));
        assertEquals(body, service.create(user, "key", request).body());
    }

    @Test
    void acceptsSubMicrosecondAlterationThatDatabasePrecisionCannotDistinguish() throws Exception {
        TransferRequest request = request(BigDecimal.ONE);
        Instant original = Instant.parse("2026-01-01T00:00:00.123456000Z");
        TransferResponse altered = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                request.amount(), "INR", TransferStatus.SUCCESS, original.plusNanos(999));
        authoritative(altered);
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(altered));

        assertEquals(altered, service.create(user, "key", request).body());
    }

    @Test
    void rejectsTimestampMismatchAtMicrosecondPrecision() throws Exception {
        TransferRequest request = request(BigDecimal.ONE);
        TransferResponse body = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                request.amount(), "INR", TransferStatus.SUCCESS, Instant.parse("2026-01-01T00:00:00.123457Z"));
        authoritative(body);
        when(snapshot.getTransferCreatedAtEpoch()).thenReturn(new BigDecimal("1767225600.123456"));
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(body));

        assertThrows(IllegalStateException.class, () -> service.create(user, "key", request));
    }

    @Test
    void acceptsHistoricalNumericTimestampSerialization() throws Exception {
        TransferRequest request = request(BigDecimal.ONE);
        TransferResponse body = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                request.amount(), "INR", TransferStatus.SUCCESS, Instant.parse("2026-01-01T00:00:00.123456789Z"));
        authoritative(body);
        ObjectNode json = mapper.valueToTree(body);
        json.put("createdAt", new BigDecimal("1767225600.123456789"));
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(json));

        assertEquals(body, service.create(user, "key", request).body());
    }

    @Test
    void newTransferStoresAndReturnsCanonicalTimestamp() throws Exception {
        var accounts = mock(AccountRepository.class);
        var users = mock(UserRepository.class);
        var transfers = mock(TransferRepository.class);
        var entries = mock(LedgerEntryRepository.class);
        var journals = mock(JournalTransactionRepository.class);
        var posting = mock(JournalPostingService.class);
        var reservations = mock(IdempotencyRecordRepository.class);
        var audit = mock(AuditService.class);
        var actor = mock(User.class);
        var source = mock(Account.class);
        var destination = mock(Account.class);
        var jsonMapper = mapper.copy();
        var worker = new TransferTransaction(accounts, users, transfers, entries, journals, posting,
                reservations, fingerprint, jsonMapper, audit);
        when(users.findById(user.id())).thenReturn(Optional.of(actor));
        when(actor.getId()).thenReturn(user.id());
        when(reservations.saveAndFlush(any(IdempotencyRecord.class))).thenAnswer(call -> call.getArgument(0));
        when(accounts.findByAccountNumber("ACC1")).thenReturn(Optional.of(source));
        when(accounts.findByAccountNumber("ACC2")).thenReturn(Optional.of(destination));
        when(source.getId()).thenReturn(sourceId);
        when(destination.getId()).thenReturn(destinationId);
        when(accounts.findByIdForUpdate(sourceId)).thenReturn(Optional.of(source));
        when(accounts.findByIdForUpdate(destinationId)).thenReturn(Optional.of(destination));
        when(source.getOwner()).thenReturn(actor);
        when(source.getCurrency()).thenReturn("INR");
        when(destination.getCurrency()).thenReturn("INR");
        when(source.getAccountNumber()).thenReturn("ACC1");
        when(destination.getAccountNumber()).thenReturn("ACC2");
        when(journals.saveAndFlush(any(JournalTransaction.class))).thenAnswer(call -> call.getArgument(0));
        when(transfers.saveAndFlush(any(Transfer.class))).thenAnswer(call -> {
            Transfer transfer = call.getArgument(0);
            ReflectionTestUtils.setField(transfer, "id", transferId);
            ReflectionTestUtils.setField(transfer, "createdAt", Instant.parse("2026-01-01T00:00:00.123456789Z"));
            return transfer;
        });

        var result = worker.execute(user, "key", request(BigDecimal.ONE));

        var reservation = org.mockito.ArgumentCaptor.forClass(IdempotencyRecord.class);
        verify(reservations).save(reservation.capture());
        assertEquals(Instant.parse("2026-01-01T00:00:00.123457Z"), result.body().createdAt());
        assertEquals("2026-01-01T00:00:00.123457Z",
                reservation.getValue().getResponseBody().get("createdAt").asText());
        assertEquals(result.body(), jsonMapper.treeToValue(reservation.getValue().getResponseBody(),
                TransferResponse.class));
    }

    @ParameterizedTest
    @CsvSource({
            "2026-01-01T00:00:00.123456123Z,2026-01-01T00:00:00.123456Z",
            "2026-01-01T00:00:00.123456789Z,2026-01-01T00:00:00.123457Z",
            "2026-01-01T00:00:00.999999800Z,2026-01-01T00:00:01Z"
    })
    void reversalReturnsCanonicalTimestampWithoutChangingPosting(String created, String persisted) throws Exception {
        var accounts = mock(AccountRepository.class);
        var users = mock(UserRepository.class);
        var transfers = mock(TransferRepository.class);
        var entries = mock(LedgerEntryRepository.class);
        var journals = mock(JournalTransactionRepository.class);
        var posting = mock(JournalPostingService.class);
        var reservations = mock(IdempotencyRecordRepository.class);
        var audit = mock(AuditService.class);
        var actor = mock(User.class);
        var source = mock(Account.class);
        var destination = mock(Account.class);
        var originalJournal = mock(JournalTransaction.class);
        var worker = new TransferTransaction(accounts, users, transfers, entries, journals, posting,
                reservations, fingerprint, mapper, audit);
        var original = new Transfer("TRF-original", source, destination, BigDecimal.TEN, "INR",
                actor, originalJournal);
        ReflectionTestUtils.setField(original, "id", transferId);
        when(transfers.findByIdForUpdate(transferId)).thenReturn(Optional.of(original));
        when(source.getId()).thenReturn(sourceId);
        when(destination.getId()).thenReturn(destinationId);
        when(source.getAccountNumber()).thenReturn("ACC1");
        when(destination.getAccountNumber()).thenReturn("ACC2");
        when(accounts.findByIdForUpdate(sourceId)).thenReturn(Optional.of(source));
        when(accounts.findByIdForUpdate(destinationId)).thenReturn(Optional.of(destination));
        when(users.findById(user.id())).thenReturn(Optional.of(actor));
        when(journals.saveAndFlush(any(JournalTransaction.class))).thenAnswer(call -> call.getArgument(0));
        var reversalId = UUID.randomUUID();
        var reversalCaptor = org.mockito.ArgumentCaptor.forClass(Transfer.class);
        when(transfers.saveAndFlush(any(Transfer.class))).thenAnswer(call -> {
            Transfer reversal = call.getArgument(0);
            ReflectionTestUtils.setField(reversal, "id", reversalId);
            ReflectionTestUtils.setField(reversal, "createdAt", Instant.parse(created));
            return reversal;
        });

        var result = worker.reverse(user, transferId);

        assertEquals(201, result.statusCode());
        assertEquals(reversalId, result.body().id());
        assertEquals("ACC2", result.body().sourceAccountId());
        assertEquals("ACC1", result.body().destinationAccountId());
        assertEquals(BigDecimal.TEN, result.body().amount());
        assertEquals("INR", result.body().currency());
        assertEquals(TransferStatus.SUCCESS, result.body().status());
        assertEquals(Instant.parse(persisted), result.body().createdAt());
        assertEquals(0, result.body().createdAt().getNano() % 1_000);
        assertEquals(ZoneOffset.UTC, OffsetDateTime.parse(
                mapper.valueToTree(result.body()).get("createdAt").asText()).getOffset());
        assertEquals(TransferStatus.REVERSED, original.getStatus());
        verify(transfers).saveAndFlush(reversalCaptor.capture());
        assertSame(original, reversalCaptor.getValue().getReversalOfTransfer());
        assertEquals(Instant.parse(created), reversalCaptor.getValue().getCreatedAt());
        verify(destination).debit(BigDecimal.TEN);
        verify(source).credit(BigDecimal.TEN);
        verify(posting).validate(argThat(journal -> journal.getTransactionType() == JournalTransactionType.REVERSAL),
                argThat(legs ->
                legs.size() == 2
                        && legs.get(0).getEntryType() == LedgerEntryType.DEBIT
                        && legs.get(0).getAccount() == destination
                        && legs.get(0).getTransfer() == reversalCaptor.getValue()
                        && legs.get(0).getAmount().compareTo(BigDecimal.TEN) == 0
                        && legs.get(1).getEntryType() == LedgerEntryType.CREDIT
                        && legs.get(1).getAccount() == source
                        && legs.get(1).getTransfer() == reversalCaptor.getValue()
                        && legs.get(1).getAmount().compareTo(BigDecimal.TEN) == 0));
        verify(entries).saveAll(any());
        verify(audit).record(eq(actor), eq("TRANSFER_REVERSED"), eq("TRANSFER"),
                eq(transferId.toString()), any());
    }

    @Test
    void bindsUuidRequestsAndAllowsReplayAfterReversal() throws Exception {
        TransferRequest request = new TransferRequest(sourceId.toString(), destinationId.toString(),
                new BigDecimal("12.5000"), "INR");
        TransferResponse body = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                request.amount(), "INR", TransferStatus.SUCCESS, NOW);
        authoritative(body);
        when(snapshot.getTransferStatus()).thenReturn("REVERSED");
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(body));
        assertEquals(body, service.create(user, "key", request).body());
        when(snapshot.getSourceId()).thenReturn(UUID.randomUUID());
        assertThrows(IllegalStateException.class, () -> service.create(user, "key", request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "destination"})
    void rejectsPersistedAccountsThatDoNotMatchTheRequest(String side) throws Exception {
        TransferRequest request = request(BigDecimal.ONE);
        TransferResponse body = new TransferResponse(transferId, "TRF-example",
                side.equals("source") ? "OTHER1" : "ACC1",
                side.equals("destination") ? "OTHER2" : "ACC2", request.amount(), "INR",
                TransferStatus.SUCCESS, NOW);
        authoritative(body);
        when(snapshot.getSourceNumber()).thenReturn(body.sourceAccountId());
        when(snapshot.getDestinationNumber()).thenReturn(body.destinationAccountId());
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(body));
        assertThrows(IllegalStateException.class, () -> service.create(user, "key", request));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1})
    void checksExpiryAgainAtFinalReplayDecision(long secondsAfterExpiry) throws Exception {
        TransferRequest request = request(BigDecimal.ONE);
        TransferResponse body = new TransferResponse(transferId, "TRF-example", "ACC1", "ACC2",
                request.amount(), "INR", TransferStatus.SUCCESS, NOW);
        authoritative(body);
        when(snapshot.getRequestHash()).thenReturn(hash(request));
        when(snapshot.getStatus()).thenReturn("COMPLETED");
        when(snapshot.getResponseStatusCode()).thenReturn(201);
        when(snapshot.getResponseJson()).thenReturn(mapper.writeValueAsString(body));
        Instant expiry = NOW.plusSeconds(60);
        when(clock.instant()).thenReturn(NOW, expiry.plusSeconds(secondsAfterExpiry));
        if (secondsAfterExpiry < 0) {
            assertEquals(201, service.create(user, "key", request).statusCode());
        } else {
            assertEquals("IDEMPOTENCY_RECORD_EXPIRED",
                    assertThrows(ConflictException.class, () -> service.create(user, "key", request)).getCode());
        }
    }

    private void authoritative(TransferResponse body) {
        when(snapshot.getTransferId()).thenReturn(transferId);
        when(snapshot.getTransferReference()).thenReturn(body.referenceId());
        when(snapshot.getTransferCreatedAtEpoch()).thenReturn(BigDecimal.valueOf(body.createdAt().getEpochSecond())
                .add(BigDecimal.valueOf(body.createdAt().getNano() / 1_000, 6)));
        when(snapshot.getSourceId()).thenReturn(sourceId);
        when(snapshot.getSourceNumber()).thenReturn("ACC1");
        when(snapshot.getDestinationId()).thenReturn(destinationId);
        when(snapshot.getDestinationNumber()).thenReturn("ACC2");
        when(snapshot.getTransferAmount()).thenReturn(body.amount());
        when(snapshot.getTransferCurrency()).thenReturn(body.currency());
        when(snapshot.getTransferStatus()).thenReturn("SUCCESS");
        when(snapshot.getInitiatedBy()).thenReturn(user.id());
    }

    private PSQLException postgresError(String sqlState, String constraint) {
        String fields = "SERROR\0C" + sqlState + "\0Mlocalized message\0"
                + (constraint == null ? "" : "n" + constraint + "\0") + "\0";
        return new PSQLException(new ServerErrorMessage(fields));
    }

    private TransferRequest request(BigDecimal amount) {
        return new TransferRequest("ACC1", "ACC2", amount, "INR");
    }

    private String hash(TransferRequest request) {
        return fingerprint.hash(request.sourceAccountId(), request.destinationAccountId(),
                request.amount(), request.currency());
    }
}
