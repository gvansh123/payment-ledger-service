package com.portfolio.ledger.account;

import com.portfolio.ledger.audit.AuditService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.exception.ForbiddenException;
import com.portfolio.ledger.ledger.JournalTransaction;
import com.portfolio.ledger.ledger.JournalTransactionType;
import com.portfolio.ledger.ledger.LedgerEntry;
import com.portfolio.ledger.ledger.LedgerEntryRepository;
import com.portfolio.ledger.ledger.LedgerEntryType;
import com.portfolio.ledger.transfer.Transfer;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountStatementTest {
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final LedgerEntryRepository entries = mock(LedgerEntryRepository.class);
    private final AccountService service = new AccountService(
            accounts, mock(UserRepository.class), mock(AuditService.class), entries);

    @Test
    void mapsTransferAndOpeningEntriesWithoutChangingPagination() {
        UUID accountId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();
        Account account = mock(Account.class);
        User owner = mock(User.class);
        when(accounts.findById(accountId)).thenReturn(Optional.of(account));
        when(account.getId()).thenReturn(accountId);
        when(account.getOwner()).thenReturn(owner);
        when(owner.getId()).thenReturn(userId);

        JournalTransaction journal = mock(JournalTransaction.class);
        when(journal.getId()).thenReturn(journalId);
        when(journal.getTransactionType()).thenReturn(JournalTransactionType.OPENING_BALANCE);
        when(journal.getReferenceId()).thenReturn("OPENING-1");
        LedgerEntry opening = mock(LedgerEntry.class);
        when(opening.getId()).thenReturn(UUID.randomUUID());
        when(opening.getJournalTransaction()).thenReturn(journal);
        when(opening.getAccount()).thenReturn(account);
        when(opening.getEntryType()).thenReturn(LedgerEntryType.CREDIT);
        when(opening.getAmount()).thenReturn(BigDecimal.TEN);
        when(opening.getCurrency()).thenReturn("INR");
        when(opening.getCreatedAt()).thenReturn(Instant.parse("2026-01-01T00:00:00Z"));

        LedgerEntry transferEntry = mock(LedgerEntry.class);
        Transfer transfer = mock(Transfer.class);
        when(transfer.getId()).thenReturn(transferId);
        when(transferEntry.getTransfer()).thenReturn(transfer);
        when(transferEntry.getJournalTransaction()).thenReturn(journal);
        when(transferEntry.getAccount()).thenReturn(account);
        var pageable = PageRequest.of(1, 2);
        when(entries.findPageByAccountId(accountId, pageable))
                .thenReturn(new PageImpl<>(List.of(transferEntry, opening), pageable, 4));

        var result = service.statement(principal(userId, UserRole.CUSTOMER), accountId.toString(), pageable);

        assertEquals(4, result.getTotalElements());
        assertEquals(1, result.getNumber());
        assertEquals(transferId, result.getContent().get(0).transferId());
        var mappedOpening = result.getContent().get(1);
        assertNull(mappedOpening.transferId());
        assertEquals(journalId, mappedOpening.journalTransactionId());
        assertEquals(JournalTransactionType.OPENING_BALANCE, mappedOpening.journalTransactionType());
        assertEquals("OPENING-1", mappedOpening.journalReference());
        assertEquals(accountId, mappedOpening.customerAccountId());
        assertEquals(BigDecimal.TEN, mappedOpening.amount());
        verify(entries).findPageByAccountId(accountId, pageable);
    }

    @Test
    void deniesAnotherCustomersStatementBeforeReadingEntries() {
        UUID accountId = UUID.randomUUID();
        Account account = mock(Account.class);
        User owner = mock(User.class);
        when(accounts.findById(accountId)).thenReturn(Optional.of(account));
        when(account.getOwner()).thenReturn(owner);
        when(owner.getId()).thenReturn(UUID.randomUUID());
        var pageable = PageRequest.of(0, 20);

        assertThrows(ForbiddenException.class, () -> service.statement(
                principal(UUID.randomUUID(), UserRole.CUSTOMER), accountId.toString(), pageable));
        verify(entries, never()).findPageByAccountId(accountId, pageable);
    }

    private static UserPrincipal principal(UUID id, UserRole role) {
        return new UserPrincipal(id, "person@example.test", "hash", role);
    }
}
