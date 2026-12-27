package com.portfolio.ledger.ledger;

import com.portfolio.ledger.account.Account;
import com.portfolio.ledger.transfer.Transfer;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "ledger_entries")
public class LedgerEntry {
    @Id
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "journal_transaction_id", nullable = false, updatable = false)
    private JournalTransaction journalTransaction;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "transfer_id", updatable = false)
    private Transfer transfer;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "account_id", updatable = false)
    private Account account;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "general_ledger_account_id", updatable = false)
    private GeneralLedgerAccount generalLedgerAccount;

    @Enumerated(EnumType.STRING)
    @Column(name = "entry_type", nullable = false, length = 8, updatable = false)
    private LedgerEntryType entryType;

    @Column(nullable = false, precision = 19, scale = 4, updatable = false)
    private BigDecimal amount;

    @Column(nullable = false, length = 3, updatable = false)
    private String currency;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected LedgerEntry() {
    }

    public LedgerEntry(
            JournalTransaction journalTransaction,
            Transfer transfer,
            Account account,
            GeneralLedgerAccount generalLedgerAccount,
            LedgerEntryType entryType,
            BigDecimal amount,
            String currency) {
        if ((account == null) == (generalLedgerAccount == null)) {
            throw new IllegalArgumentException("Exactly one customer or general-ledger account is required");
        }
        this.journalTransaction = Objects.requireNonNull(journalTransaction, "journalTransaction is required");
        this.transfer = transfer;
        this.account = account;
        this.generalLedgerAccount = generalLedgerAccount;
        this.entryType = Objects.requireNonNull(entryType, "entryType is required");
        this.amount = Objects.requireNonNull(amount, "amount is required");
        this.currency = Objects.requireNonNull(currency, "currency is required");
    }

    @PrePersist
    void prePersist() {
        id = id == null ? UUID.randomUUID() : id;
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    public UUID getId() {
        return id;
    }

    public JournalTransaction getJournalTransaction() {
        return journalTransaction;
    }

    public Transfer getTransfer() {
        return transfer;
    }

    public Account getAccount() {
        return account;
    }

    public GeneralLedgerAccount getGeneralLedgerAccount() {
        return generalLedgerAccount;
    }

    public LedgerEntryType getEntryType() {
        return entryType;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
