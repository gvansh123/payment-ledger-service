package com.portfolio.ledger.account;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JournalIntegrityValidatorTest {
    private static final UUID SOURCE = UUID.randomUUID();
    private static final UUID DESTINATION = UUID.randomUUID();
    private static final UUID ORIGINAL_ID = UUID.randomUUID();
    private static final UUID JOURNAL_ID = UUID.randomUUID();
    private static final BigDecimal TEN = new BigDecimal("10.0000");

    @Test
    void acceptsValidTransferAndReversedOriginal() {
        var stats = entries(2, TEN, TEN, false, false, false, false, 1, 1, 0, 0);
        assertTrue(JournalIntegrityValidator.journalIssues(journal("TRANSFER", transfer("SUCCESS", null, null), stats))
                .isEmpty());
        assertTrue(JournalIntegrityValidator.journalIssues(journal("TRANSFER", transfer("REVERSED", null, null), stats))
                .isEmpty());
    }

    @Test
    void detectsEmptyUnbalancedAndInvalidEntries() {
        var empty = entries(0, BigDecimal.ZERO, BigDecimal.ZERO, false, false, false, false, 0, 0, 0, 0);
        assertTrue(JournalIntegrityValidator.journalIssues(journal("TRANSFER", transfer("SUCCESS", null, null), empty))
                .contains("INVALID_ENTRY_COUNT"));

        var invalid = entries(2, TEN, BigDecimal.ONE, true, true, true, true, 0, 1, 0, 0);
        List<String> issues = JournalIntegrityValidator.journalIssues(
                journal("TRANSFER", transfer("SUCCESS", null, null), invalid));
        assertTrue(issues.containsAll(List.of("UNBALANCED", "INVALID_AMOUNT_OR_ENTRY_TYPE",
                "INVALID_ACCOUNT_REFERENCE", "CURRENCY_MISMATCH", "INVALID_ENTRY_TRANSFER",
                "INVALID_TRANSFER_ENTRIES")));
    }

    @Test
    void detectsMissingTransferAndDuplicateTransferLeg() {
        var duplicated = entries(2, TEN, TEN, false, false, false, false, 2, 0, 0, 0);
        var missing = new JournalIntegrityValidator.JournalFact(JOURNAL_ID, "TRANSFER", "INR",
                null, 0, null, duplicated);
        assertTrue(JournalIntegrityValidator.journalIssues(missing)
                .containsAll(List.of("INVALID_TRANSFER_ASSOCIATION", "INVALID_TRANSFER_ENTRIES")));
    }

    @Test
    void validatesOpeningBalanceEquityAndTransferAbsence() {
        var validEntries = entries(2, TEN, TEN, false, false, false, false, 0, 0, 1, 1);
        var opening = new JournalIntegrityValidator.JournalFact(
                JOURNAL_ID, "OPENING_BALANCE", "INR", SOURCE, 0, null, validEntries);
        assertTrue(JournalIntegrityValidator.journalIssues(opening).isEmpty());

        var invalidEntries = entries(2, TEN, TEN, false, false, false, false, 0, 0, 1, 0);
        var invalid = new JournalIntegrityValidator.JournalFact(
                JOURNAL_ID, "OPENING_BALANCE", "INR", SOURCE, 1, transfer("SUCCESS", null, null), invalidEntries);
        assertTrue(JournalIntegrityValidator.journalIssues(invalid).contains("INVALID_OPENING_BALANCE"));
    }

    @Test
    void validatesReversalStatusOriginalAccountsAndAmount() {
        var original = new JournalIntegrityValidator.OriginalFact(
                ORIGINAL_ID, "REVERSED", null, SOURCE, DESTINATION, TEN, "INR");
        var valid = transfer("SUCCESS", ORIGINAL_ID, original);
        var stats = entries(2, TEN, TEN, false, false, false, false, 1, 1, 0, 0);
        assertTrue(JournalIntegrityValidator.journalIssues(journal("REVERSAL", valid, stats)).isEmpty());
        assertTrue(JournalIntegrityValidator.transferIssues(valid).isEmpty());

        var wrongAccounts = new JournalIntegrityValidator.TransferFact(
                UUID.randomUUID(), "SUCCESS", SOURCE, DESTINATION, TEN, "INR",
                JOURNAL_ID, true, true, ORIGINAL_ID, original, 0, 1);
        var wrongAmountOriginal = new JournalIntegrityValidator.OriginalFact(
                ORIGINAL_ID, "REVERSED", null, SOURCE, DESTINATION, BigDecimal.ONE, "INR");
        var wrongAmount = transfer("SUCCESS", ORIGINAL_ID, wrongAmountOriginal);
        var wrongStatus = transfer("REVERSED", ORIGINAL_ID, original);
        for (var invalid : List.of(wrongAccounts, wrongAmount, wrongStatus)) {
            assertTrue(JournalIntegrityValidator.journalIssues(journal("REVERSAL", invalid, stats))
                    .contains("INVALID_REVERSAL"));
        }
        assertTrue(JournalIntegrityValidator.transferIssues(wrongStatus).contains("INVALID_REVERSED_TRANSFER"));
    }

    @Test
    void detectsMissingJournalAndMissingOrDuplicateReversals() {
        var missingJournal = new JournalIntegrityValidator.TransferFact(
                UUID.randomUUID(), "SUCCESS", SOURCE, DESTINATION, TEN, "INR",
                null, false, false, null, null, 0, 0);
        assertEquals(List.of("MISSING_POSTED_JOURNAL"),
                JournalIntegrityValidator.transferIssues(missingJournal));
        for (long reversalCount : List.of(0L, 2L)) {
            var original = new JournalIntegrityValidator.TransferFact(
                    ORIGINAL_ID, "REVERSED", SOURCE, DESTINATION, TEN, "INR",
                    JOURNAL_ID, true, true, null, null, reversalCount, 0);
            assertTrue(JournalIntegrityValidator.transferIssues(original).contains("INVALID_REVERSED_TRANSFER"));
        }
    }

    @Test
    void rejectsReversalChainsAndMismatchedOriginalCurrencyOrStatus() {
        var stats = entries(2, TEN, TEN, false, false, false, false, 1, 1, 0, 0);
        for (var original : List.of(
                new JournalIntegrityValidator.OriginalFact(
                        ORIGINAL_ID, "SUCCESS", null, SOURCE, DESTINATION, TEN, "INR"),
                new JournalIntegrityValidator.OriginalFact(
                        ORIGINAL_ID, "REVERSED", UUID.randomUUID(), SOURCE, DESTINATION, TEN, "INR"),
                new JournalIntegrityValidator.OriginalFact(
                        ORIGINAL_ID, "REVERSED", null, SOURCE, DESTINATION, TEN, "USD"))) {
            var reversal = transfer("SUCCESS", ORIGINAL_ID, original);
            assertTrue(JournalIntegrityValidator.journalIssues(journal("REVERSAL", reversal, stats))
                    .contains("INVALID_REVERSAL"));
            assertTrue(JournalIntegrityValidator.transferIssues(reversal).contains("INVALID_REVERSAL"));
        }
    }

    @Test
    void reportsFinancialHistoryOnNonPostedTransfers() {
        var failed = new JournalIntegrityValidator.TransferFact(
                UUID.randomUUID(), "FAILED", SOURCE, DESTINATION, TEN, "INR",
                JOURNAL_ID, true, true, null, null, 0, 0);
        assertEquals(List.of("NON_POSTED_FINANCIAL_HISTORY"), JournalIntegrityValidator.transferIssues(failed));
    }

    @Test
    void reportsNonPositiveOrNonNumericTransferAmounts() {
        for (BigDecimal amount : java.util.Arrays.asList(BigDecimal.ZERO, BigDecimal.ONE.negate(), null)) {
            var invalid = new JournalIntegrityValidator.TransferFact(
                    UUID.randomUUID(), "SUCCESS", SOURCE, DESTINATION, amount, "INR",
                    JOURNAL_ID, true, true, null, null, 0, 0);
            assertTrue(JournalIntegrityValidator.transferIssues(invalid).contains("INVALID_TRANSFER_AMOUNT"));
        }
    }

    private static JournalIntegrityValidator.JournalFact journal(
            String type, JournalIntegrityValidator.TransferFact transfer, JournalIntegrityValidator.EntryStats entries) {
        return new JournalIntegrityValidator.JournalFact(JOURNAL_ID, type, "INR", null, 1, transfer, entries);
    }

    private static JournalIntegrityValidator.TransferFact transfer(
            String status, UUID reversalOf, JournalIntegrityValidator.OriginalFact original) {
        return new JournalIntegrityValidator.TransferFact(
                UUID.randomUUID(), status, reversalOf == null ? SOURCE : DESTINATION,
                reversalOf == null ? DESTINATION : SOURCE, TEN, "INR", JOURNAL_ID,
                true, true, reversalOf, original, 0, reversalOf == null ? 0 : 1);
    }

    private static JournalIntegrityValidator.EntryStats entries(
            long count, BigDecimal debit, BigDecimal credit, boolean amount, boolean account,
            boolean currency, boolean transfer, long transferDebits, long transferCredits,
            long openingCredits, long openingDebits) {
        return new JournalIntegrityValidator.EntryStats(count, debit, credit, amount, account, currency,
                transfer, transferDebits, transferCredits, openingCredits, openingDebits);
    }
}
