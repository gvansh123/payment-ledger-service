package com.portfolio.ledger.ledger;

import com.portfolio.ledger.account.Account;
import com.portfolio.ledger.user.User;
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
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "journal_transactions", uniqueConstraints = @UniqueConstraint(
        name = "uq_journal_transactions_opening_balance_account", columnNames = "opening_balance_account_id"))
public class JournalTransaction {
    @Id
    private UUID id;

    @Column(name = "reference_id", nullable = false, unique = true, length = 128)
    private String referenceId;

    @Enumerated(EnumType.STRING)
    @Column(name = "transaction_type", nullable = false, length = 32)
    private JournalTransactionType transactionType;

    @Column(length = 1000)
    private String description;

    @Column(nullable = false, length = 3)
    private String currency;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "actor_id")
    private User actor;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "opening_balance_account_id")
    private Account openingBalanceAccount;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected JournalTransaction() {
    }

    public JournalTransaction(
            String referenceId,
            JournalTransactionType transactionType,
            String description,
            String currency,
            User actor,
            Account openingBalanceAccount) {
        this.referenceId = referenceId;
        this.transactionType = transactionType;
        this.description = description;
        this.currency = currency;
        this.actor = actor;
        this.openingBalanceAccount = openingBalanceAccount;
    }

    @PrePersist
    void prePersist() {
        id = id == null ? UUID.randomUUID() : id;
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    public UUID getId() {
        return id;
    }

    public String getReferenceId() {
        return referenceId;
    }

    public JournalTransactionType getTransactionType() {
        return transactionType;
    }

    public String getDescription() {
        return description;
    }

    public String getCurrency() {
        return currency;
    }

    public User getActor() {
        return actor;
    }

    public Account getOpeningBalanceAccount() {
        return openingBalanceAccount;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
