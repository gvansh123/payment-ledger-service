package com.portfolio.ledger.account;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class JournalIntegrityValidator {
    private JournalIntegrityValidator() {
    }

    static List<String> journalIssues(JournalFact journal) {
        List<String> issues = new ArrayList<>();
        EntryStats entries = journal.entries();
        TransferFact transfer = journal.transfer();
        if (entries.count() != 2) {
            issues.add("INVALID_ENTRY_COUNT");
        }
        if (entries.debits().compareTo(entries.credits()) != 0) {
            issues.add("UNBALANCED");
        }
        if (entries.invalidAmountOrType()) {
            issues.add("INVALID_AMOUNT_OR_ENTRY_TYPE");
        }
        if (entries.invalidAccount()) {
            issues.add("INVALID_ACCOUNT_REFERENCE");
        }
        if (entries.invalidCurrency() || journal.currency() == null
                || !journal.currency().matches("[A-Z]{3}")
                || transfer != null && !Objects.equals(journal.currency(), transfer.currency())) {
            issues.add("CURRENCY_MISMATCH");
        }
        if (entries.invalidEntryTransfer()) {
            issues.add("INVALID_ENTRY_TRANSFER");
        }
        if ("TRANSFER".equals(journal.type()) || "REVERSAL".equals(journal.type())) {
            if (journal.transferCount() != 1 || transfer == null || !posted(transfer.status())
                    || journal.openingAccountId() != null) {
                issues.add("INVALID_TRANSFER_ASSOCIATION");
            }
            if (entries.transferDebits() != 1 || entries.transferCredits() != 1) {
                issues.add("INVALID_TRANSFER_ENTRIES");
            }
            if ("TRANSFER".equals(journal.type()) && transfer != null && transfer.reversalOf() != null) {
                issues.add("INVALID_TRANSFER_TYPE");
            }
            if ("REVERSAL".equals(journal.type()) && !validReversal(transfer)) {
                issues.add("INVALID_REVERSAL");
            }
        } else if ("OPENING_BALANCE".equals(journal.type())) {
            if (journal.openingAccountId() == null || journal.transferCount() != 0
                    || entries.openingCredits() != 1 || entries.openingDebits() != 1
                    || entries.debits().compareTo(entries.credits()) != 0) {
                issues.add("INVALID_OPENING_BALANCE");
            }
        } else {
            issues.add("INVALID_JOURNAL_TYPE");
        }
        return List.copyOf(issues);
    }

    static List<String> transferIssues(TransferFact transfer) {
        List<String> issues = new ArrayList<>();
        if (transfer.amount() == null || transfer.amount().signum() <= 0) {
            issues.add("INVALID_TRANSFER_AMOUNT");
        }
        if (posted(transfer.status()) && !transfer.journalPresent()) {
            issues.add("MISSING_POSTED_JOURNAL");
        }
        if (!posted(transfer.status()) && (transfer.journalId() != null || transfer.hasEntries())) {
            issues.add("NON_POSTED_FINANCIAL_HISTORY");
        }
        if ("REVERSED".equals(transfer.status())
                && (transfer.reversalOf() != null || transfer.successfulReversalsOfThis() != 1)) {
            issues.add("INVALID_REVERSED_TRANSFER");
        }
        if ("SUCCESS".equals(transfer.status()) && transfer.reversalOf() != null && !validReversal(transfer)) {
            issues.add("INVALID_REVERSAL");
        }
        return List.copyOf(issues);
    }

    private static boolean validReversal(TransferFact transfer) {
        if (transfer == null || !"SUCCESS".equals(transfer.status()) || transfer.reversalOf() == null
                || transfer.original() == null || transfer.successfulReversalsOfOriginal() != 1) {
            return false;
        }
        OriginalFact original = transfer.original();
        return Objects.equals(transfer.reversalOf(), original.id())
                && "REVERSED".equals(original.status())
                && original.reversalOf() == null
                && transfer.source() != null && Objects.equals(transfer.source(), original.destination())
                && transfer.destination() != null && Objects.equals(transfer.destination(), original.source())
                && transfer.amount() != null && original.amount() != null
                && transfer.amount().compareTo(original.amount()) == 0
                && transfer.currency() != null && Objects.equals(transfer.currency(), original.currency());
    }

    private static boolean posted(String status) {
        return "SUCCESS".equals(status) || "REVERSED".equals(status);
    }

    record OriginalFact(
            UUID id, String status, UUID reversalOf, UUID source, UUID destination,
            BigDecimal amount, String currency) {
    }

    record TransferFact(
            UUID id, String status, UUID source, UUID destination, BigDecimal amount, String currency,
            UUID journalId, boolean journalPresent, boolean hasEntries, UUID reversalOf, OriginalFact original,
            long successfulReversalsOfThis, long successfulReversalsOfOriginal) {
    }

    record EntryStats(
            long count, BigDecimal debits, BigDecimal credits,
            boolean invalidAmountOrType, boolean invalidAccount, boolean invalidCurrency,
            boolean invalidEntryTransfer, long transferDebits, long transferCredits,
            long openingCredits, long openingDebits) {
    }

    record JournalFact(
            UUID id, String type, String currency, UUID openingAccountId, long transferCount,
            TransferFact transfer, EntryStats entries) {
    }
}
