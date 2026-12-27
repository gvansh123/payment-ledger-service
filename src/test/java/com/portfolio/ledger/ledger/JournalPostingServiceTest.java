package com.portfolio.ledger.ledger;

import com.portfolio.ledger.account.Account;
import com.portfolio.ledger.transfer.Transfer;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JournalPostingServiceTest {
    private final JournalPostingService service = new JournalPostingService();
    private final User actor = new User("actor@example.test", "hash", UserRole.CUSTOMER);
    private final Account source = new Account("ACC1001", actor, "INR");
    private final Account destination = new Account("ACC1002", actor, "INR");

    @Test
    void acceptsBalancedCustomerAccountTransferEntries() {
        JournalTransaction journal = transferJournal("INR");
        Transfer transfer = transfer(journal, new BigDecimal("10.0000"), "INR");

        assertDoesNotThrow(() -> service.validate(journal, transferEntries(
                journal, transfer, new BigDecimal("10.0000"), new BigDecimal("10.0000"), "INR")));
    }

    @Test
    void acceptsTransferJournalWhenOriginalTransferIsReversed() {
        JournalTransaction journal = transferJournal("INR");
        Transfer transfer = transfer(journal, new BigDecimal("10.0000"), "INR");
        transfer.markReversed();

        assertDoesNotThrow(() -> service.validate(journal, transferEntries(
                journal, transfer, new BigDecimal("10.0000"), new BigDecimal("10.0000"), "INR")));
    }

    @Test
    void acceptsReversalJournalForSuccessfulReversalOfReversedOriginal() {
        Transfer original = transfer(transferJournal("INR"), new BigDecimal("10.0000"), "INR");
        original.markReversed();
        JournalTransaction journal = reversalJournal("INR");
        Transfer reversal = reversal(journal, original, destination, source, new BigDecimal("10.0000"));

        assertDoesNotThrow(() -> service.validate(journal, reversalEntries(
                journal, reversal, new BigDecimal("10.0000"))));
    }

    @Test
    void rejectsReversalTransferThatIsNotSuccessful() {
        Transfer original = transfer(transferJournal("INR"), new BigDecimal("10.0000"), "INR");
        original.markReversed();
        JournalTransaction journal = reversalJournal("INR");
        Transfer reversal = reversal(journal, original, destination, source, new BigDecimal("10.0000"));
        reversal.markReversed();

        assertThrows(IllegalArgumentException.class, () -> service.validate(
                journal, reversalEntries(journal, reversal, new BigDecimal("10.0000"))));
    }

    @Test
    void rejectsReversalWithAccountsThatAreNotInverseToOriginal() {
        Transfer original = transfer(transferJournal("INR"), new BigDecimal("10.0000"), "INR");
        original.markReversed();
        JournalTransaction journal = reversalJournal("INR");
        Transfer reversal = reversal(journal, original, source, destination, new BigDecimal("10.0000"));

        assertThrows(IllegalArgumentException.class, () -> service.validate(
                journal, transferEntries(journal, reversal,
                        new BigDecimal("10.0000"), new BigDecimal("10.0000"), "INR")));
    }

    @Test
    void rejectsReversalWithAmountDifferentFromOriginal() {
        Transfer original = transfer(transferJournal("INR"), new BigDecimal("10.0000"), "INR");
        original.markReversed();
        JournalTransaction journal = reversalJournal("INR");
        Transfer reversal = reversal(journal, original, destination, source, new BigDecimal("9.0000"));

        assertThrows(IllegalArgumentException.class, () -> service.validate(
                journal, reversalEntries(journal, reversal, new BigDecimal("9.0000"))));
    }

    @Test
    void acceptsBalancedGeneralLedgerOpeningBalanceEntries() {
        JournalTransaction journal = openingJournal("INR");
        GeneralLedgerAccount equity = equity("INR");
        List<LedgerEntry> entries = List.of(
                new LedgerEntry(journal, null, source, null, LedgerEntryType.CREDIT,
                        new BigDecimal("10.0000"), "INR"),
                new LedgerEntry(journal, null, null, equity, LedgerEntryType.DEBIT,
                        new BigDecimal("10.0000"), "INR"));

        assertDoesNotThrow(() -> service.validate(journal, entries));
    }

    @Test
    void rejectsEntriesWithBothCustomerAndGeneralLedgerAccounts() {
        JournalTransaction journal = transferJournal("INR");

        assertThrows(IllegalArgumentException.class, () -> new LedgerEntry(
                journal, null, source, equity("INR"), LedgerEntryType.DEBIT,
                new BigDecimal("10.0000"), "INR"));
    }

    @Test
    void rejectsEntriesWithNeitherCustomerNorGeneralLedgerAccount() {
        JournalTransaction journal = transferJournal("INR");

        assertThrows(IllegalArgumentException.class, () -> new LedgerEntry(
                journal, null, null, null, LedgerEntryType.DEBIT,
                new BigDecimal("10.0000"), "INR"));
    }

    @Test
    void rejectsNonPositiveAmounts() {
        JournalTransaction journal = transferJournal("INR");
        Transfer transfer = transfer(journal, BigDecimal.ONE, "INR");

        for (BigDecimal amount : List.of(BigDecimal.ZERO, BigDecimal.ONE.negate())) {
            assertThrows(IllegalArgumentException.class, () -> service.validate(journal, transferEntries(
                    journal, transfer, amount, amount, "INR")));
        }
    }

    @Test
    void rejectsCurrencyMismatch() {
        JournalTransaction journal = transferJournal("INR");
        Transfer transfer = transfer(journal, BigDecimal.ONE, "INR");

        assertThrows(IllegalArgumentException.class, () -> service.validate(journal, transferEntries(
                journal, transfer, BigDecimal.ONE, BigDecimal.ONE, "USD")));
    }

    @Test
    void acceptsBalancedJournal() {
        JournalTransaction journal = openingJournal("INR");
        GeneralLedgerAccount equity = equity("INR");
        List<LedgerEntry> entries = List.of(
                new LedgerEntry(journal, null, source, null, LedgerEntryType.CREDIT,
                        new BigDecimal("25.0000"), "INR"),
                new LedgerEntry(journal, null, null, equity, LedgerEntryType.DEBIT,
                        new BigDecimal("25.0000"), "INR"));

        assertDoesNotThrow(() -> service.validate(journal, entries));
    }

    @Test
    void rejectsUnbalancedJournal() {
        JournalTransaction journal = transferJournal("INR");
        Transfer transfer = transfer(journal, new BigDecimal("10.0000"), "INR");

        assertThrows(IllegalArgumentException.class, () -> service.validate(journal, transferEntries(
                journal, transfer, new BigDecimal("10.0000"), new BigDecimal("9.0000"), "INR")));
    }

    private JournalTransaction transferJournal(String currency) {
        return new JournalTransaction("TRANSFER-test", JournalTransactionType.TRANSFER,
                null, currency, actor, null);
    }

    private JournalTransaction openingJournal(String currency) {
        return new JournalTransaction("OPENING-test", JournalTransactionType.OPENING_BALANCE,
                null, currency, actor, source);
    }

    private JournalTransaction reversalJournal(String currency) {
        return new JournalTransaction("REVERSAL-test", JournalTransactionType.REVERSAL,
                null, currency, actor, null);
    }

    private Transfer transfer(JournalTransaction journal, BigDecimal amount, String currency) {
        return new Transfer("TRF-test", source, destination, amount, currency, actor, journal);
    }

    private Transfer reversal(
            JournalTransaction journal,
            Transfer original,
            Account reversalSource,
            Account reversalDestination,
            BigDecimal amount) {
        Transfer transfer = new Transfer("TRF-reversal-test", reversalSource, reversalDestination,
                amount, original.getCurrency(), actor, journal);
        transfer.setReversalOfTransfer(original);
        return transfer;
    }

    private List<LedgerEntry> transferEntries(
            JournalTransaction journal,
            Transfer transfer,
            BigDecimal debitAmount,
            BigDecimal creditAmount,
            String currency) {
        return List.of(
                new LedgerEntry(journal, transfer, source, null, LedgerEntryType.DEBIT, debitAmount, currency),
                new LedgerEntry(journal, transfer, destination, null, LedgerEntryType.CREDIT, creditAmount, currency));
    }

    private List<LedgerEntry> reversalEntries(
            JournalTransaction journal, Transfer reversal, BigDecimal amount) {
        return List.of(
                new LedgerEntry(journal, reversal, reversal.getSourceAccount(), null,
                        LedgerEntryType.DEBIT, amount, "INR"),
                new LedgerEntry(journal, reversal, reversal.getDestinationAccount(), null,
                        LedgerEntryType.CREDIT, amount, "INR"));
    }

    private GeneralLedgerAccount equity(String currency) {
        return new GeneralLedgerAccount("OPENING_BALANCE_EQUITY_" + currency,
                "Opening Balance Equity (" + currency + ")", GeneralLedgerAccountType.EQUITY, currency);
    }
}
