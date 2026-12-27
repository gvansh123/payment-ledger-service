package com.portfolio.ledger.ledger;

import com.portfolio.ledger.transfer.Transfer;
import com.portfolio.ledger.transfer.TransferStatus;
import com.portfolio.ledger.account.Account;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

@Service
public class JournalPostingService {
    public void validate(JournalTransaction journal, List<LedgerEntry> entries) {
        Objects.requireNonNull(journal, "Journal transaction is required");
        Objects.requireNonNull(entries, "Journal entries are required");
        if (entries.size() < 2) {
            throw new IllegalArgumentException("A journal must contain at least two entries");
        }
        if (journal.getTransactionType() == null) {
            throw new IllegalArgumentException("Journal transaction type is required");
        }
        if (journal.getCurrency() == null || !journal.getCurrency().matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("Journal currency must be a three-letter uppercase code");
        }

        BigDecimal debits = BigDecimal.ZERO;
        BigDecimal credits = BigDecimal.ZERO;
        for (LedgerEntry entry : entries) {
            if (entry == null) {
                throw new IllegalArgumentException("Journal entries cannot contain null values");
            }
            if (!sameJournal(entry.getJournalTransaction(), journal)) {
                throw new IllegalArgumentException("Every entry must belong to the journal being posted");
            }
            if (entry.getAmount().signum() <= 0) {
                throw new IllegalArgumentException("Journal entry amounts must be positive");
            }
            if (!journal.getCurrency().equals(entry.getCurrency())) {
                throw new IllegalArgumentException("Journal entries must use the journal currency");
            }
            if (entry.getAccount() != null
                    && !journal.getCurrency().equals(entry.getAccount().getCurrency())) {
                throw new IllegalArgumentException("Customer account currency must match the journal currency");
            }
            if (entry.getGeneralLedgerAccount() != null
                    && !journal.getCurrency().equals(entry.getGeneralLedgerAccount().getCurrency())) {
                throw new IllegalArgumentException("General-ledger account currency must match the journal currency");
            }
            if (entry.getTransfer() != null
                    && !journal.getCurrency().equals(entry.getTransfer().getCurrency())) {
                throw new IllegalArgumentException("Transfer currency must match the journal currency");
            }

            if (entry.getEntryType() == LedgerEntryType.DEBIT) {
                debits = debits.add(entry.getAmount());
            } else {
                credits = credits.add(entry.getAmount());
            }
        }

        if (debits.compareTo(credits) != 0) {
            throw new IllegalArgumentException("Journal debits and credits must balance");
        }

        switch (journal.getTransactionType()) {
            case OPENING_BALANCE -> validateOpeningBalance(journal, entries);
            case TRANSFER -> validateTransfer(journal, entries, false);
            case REVERSAL -> validateTransfer(journal, entries, true);
        }
    }

    private void validateOpeningBalance(JournalTransaction journal, List<LedgerEntry> entries) {
        if (entries.size() != 2 || journal.getOpeningBalanceAccount() == null) {
            throw new IllegalArgumentException("Opening-balance journals require one customer credit and one equity debit");
        }

        long customerCredits = entries.stream()
                .filter(entry -> entry.getEntryType() == LedgerEntryType.CREDIT)
                .filter(entry -> entry.getAccount() != null)
                .filter(entry -> entry.getGeneralLedgerAccount() == null)
                .filter(entry -> entry.getTransfer() == null)
                .filter(entry -> sameAccount(entry.getAccount(), journal.getOpeningBalanceAccount()))
                .count();
        long equityDebits = entries.stream()
                .filter(entry -> entry.getEntryType() == LedgerEntryType.DEBIT)
                .filter(entry -> entry.getAccount() == null)
                .filter(entry -> entry.getGeneralLedgerAccount() != null)
                .filter(entry -> entry.getGeneralLedgerAccount().getAccountType() == GeneralLedgerAccountType.EQUITY)
                .filter(entry -> entry.getTransfer() == null)
                .count();
        if (customerCredits != 1 || equityDebits != 1) {
            throw new IllegalArgumentException("Opening-balance journals require one customer credit and one equity debit");
        }
    }

    private void validateTransfer(JournalTransaction journal, List<LedgerEntry> entries, boolean reversal) {
        if (entries.size() != 2 || journal.getOpeningBalanceAccount() != null) {
            throw new IllegalArgumentException("Transfer journals require exactly one customer debit and one customer credit");
        }

        LedgerEntry debit = singleEntry(entries, LedgerEntryType.DEBIT);
        LedgerEntry credit = singleEntry(entries, LedgerEntryType.CREDIT);
        Transfer transfer = debit.getTransfer();
        if (transfer == null
                || !sameTransfer(credit.getTransfer(), transfer)
                || !sameJournal(transfer.getJournalTransaction(), journal)
                || !hasValidTransferStatus(transfer, reversal)
                || debit.getAccount() == null
                || credit.getAccount() == null
                || debit.getGeneralLedgerAccount() != null
                || credit.getGeneralLedgerAccount() != null
                || !sameAccount(debit.getAccount(), transfer.getSourceAccount())
                || !sameAccount(credit.getAccount(), transfer.getDestinationAccount())
                || debit.getAmount().compareTo(transfer.getAmount()) != 0
                || credit.getAmount().compareTo(transfer.getAmount()) != 0
                || !reversal && transfer.getReversalOfTransfer() != null
                || reversal && !isValidReversal(transfer)) {
            throw new IllegalArgumentException("Transfer journal entries must match the transfer's customer accounts and identity");
        }
    }

    private boolean hasValidTransferStatus(Transfer transfer, boolean reversal) {
        if (reversal) {
            return transfer.getStatus() == TransferStatus.SUCCESS;
        }
        return transfer.getStatus() == TransferStatus.SUCCESS
                || transfer.getStatus() == TransferStatus.REVERSED;
    }

    private boolean isValidReversal(Transfer reversal) {
        Transfer original = reversal.getReversalOfTransfer();
        return original != null
                && original.getReversalOfTransfer() == null
                && original.getStatus() == TransferStatus.REVERSED
                && sameAccount(reversal.getSourceAccount(), original.getDestinationAccount())
                && sameAccount(reversal.getDestinationAccount(), original.getSourceAccount())
                && reversal.getAmount().compareTo(original.getAmount()) == 0
                && reversal.getCurrency().equals(original.getCurrency());
    }

    private boolean sameJournal(JournalTransaction left, JournalTransaction right) {
        return left == right || left != null && right != null
                && left.getId() != null && left.getId().equals(right.getId());
    }

    private boolean sameTransfer(Transfer left, Transfer right) {
        return left == right || left != null && right != null
                && left.getId() != null && left.getId().equals(right.getId());
    }

    private boolean sameAccount(Account left, Account right) {
        return left == right || left != null && right != null
                && left.getId() != null && left.getId().equals(right.getId());
    }

    private LedgerEntry singleEntry(List<LedgerEntry> entries, LedgerEntryType type) {
        List<LedgerEntry> matching = entries.stream()
                .filter(entry -> entry.getEntryType() == type)
                .toList();
        if (matching.size() != 1) {
            throw new IllegalArgumentException("Transfer journals require exactly one debit and one credit");
        }
        return matching.getFirst();
    }
}
