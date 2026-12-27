package com.portfolio.ledger.account;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReconciliationRepositoryTest {
    @Test
    void requestsOnlyTheDesiredIssuePageAndReadsTheDatabaseCount() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        AtomicReference<String> sql = new AtomicReference<>();
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            sql.set(invocation.getArgument(0));
            return statement;
        });
        UUID accountId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();
        ResultSet row = emptyOpening(journalId, accountId);
        when(row.getLong("total_count")).thenReturn(3L);
        doAnswer(invocation -> {
            PreparedStatementCreator creator = invocation.getArgument(0);
            RowCallbackHandler handler = invocation.getArgument(1);
            creator.createPreparedStatement(connection);
            handler.processRow(row);
            return null;
        }).when(jdbc).query(any(PreparedStatementCreator.class), any(RowCallbackHandler.class));

        var page = new ReconciliationRepository(jdbc).findIntegrityIssues(PageRequest.of(1, 1));

        assertEquals(3, page.getTotalElements());
        assertEquals(1, page.getNumberOfElements());
        assertEquals(journalId, page.getContent().getFirst().subjectId());
        assertEquals(List.of(accountId), page.getContent().getFirst().accountIds());
        assertEquals(List.of("INVALID_ENTRY_COUNT", "INVALID_OPENING_BALANCE"),
                page.getContent().getFirst().issues());
        assertTrue(sql.get().contains("SELECT COUNT(*) AS total_count FROM issue_rows"));
        assertTrue(sql.get().contains("ORDER BY sort_rank, subject_id LIMIT ? OFFSET ?"));
        verify(statement).setInt(1, 1);
        verify(statement).setLong(2, 1);
        verify(jdbc).query(any(PreparedStatementCreator.class), any(RowCallbackHandler.class));
    }

    @Test
    void preservesTotalForAnEmptyPageBeyondTheLastIssue() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ResultSet row = mock(ResultSet.class);
        when(row.getLong("total_count")).thenReturn(3L);
        doAnswer(invocation -> {
            RowCallbackHandler handler = invocation.getArgument(1);
            handler.processRow(row);
            return null;
        }).when(jdbc).query(any(PreparedStatementCreator.class), any(RowCallbackHandler.class));

        var page = new ReconciliationRepository(jdbc).findIntegrityIssues(PageRequest.of(5, 1));

        assertTrue(page.isEmpty());
        assertEquals(3, page.getTotalElements());
    }

    @Test
    void mapsTransferAndOrphanIssuesFromTheReturnedPage() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UUID accountId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        ResultSet orphan = mock(ResultSet.class);
        when(orphan.getLong("total_count")).thenReturn(2L);
        when(orphan.getObject("subject_id", UUID.class)).thenReturn(UUID.randomUUID());
        when(orphan.getString("subject_type")).thenReturn("LEDGER_ENTRY");
        when(orphan.getString("account_ids")).thenReturn(accountId.toString());
        when(orphan.getString("issue_names")).thenReturn("MISSING_JOURNAL");
        ResultSet transfer = mock(ResultSet.class);
        when(transfer.getLong("total_count")).thenReturn(2L);
        when(transfer.getObject("subject_id", UUID.class)).thenReturn(transferId);
        when(transfer.getObject("transfer_id", UUID.class)).thenReturn(transferId);
        when(transfer.getString("subject_type")).thenReturn("TRANSFER");
        when(transfer.getString("transfer_status")).thenReturn("SUCCESS");
        when(transfer.getString("account_ids")).thenReturn(accountId.toString());
        when(transfer.getString("issue_names")).thenReturn("INVALID_TRANSFER_AMOUNT,MISSING_POSTED_JOURNAL");
        doAnswer(invocation -> {
            RowCallbackHandler handler = invocation.getArgument(1);
            handler.processRow(orphan);
            handler.processRow(transfer);
            return null;
        }).when(jdbc).query(any(PreparedStatementCreator.class), any(RowCallbackHandler.class));

        var page = new ReconciliationRepository(jdbc).findIntegrityIssues(PageRequest.of(0, 2));

        assertEquals(2, page.getTotalElements());
        assertEquals(List.of("MISSING_JOURNAL"), page.getContent().get(0).issues());
        assertEquals(List.of("INVALID_TRANSFER_AMOUNT", "MISSING_POSTED_JOURNAL"),
                page.getContent().get(1).issues());
        assertEquals(List.of(accountId), page.getContent().get(1).accountIds());
    }

    @Test
    void rejectsDisagreementBetweenSqlAndJournalValidation() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ResultSet row = emptyOpening(UUID.randomUUID(), UUID.randomUUID());
        when(row.getLong("total_count")).thenReturn(1L);
        when(row.getString("issue_names")).thenReturn("UNBALANCED");
        doAnswer(invocation -> {
            RowCallbackHandler handler = invocation.getArgument(1);
            handler.processRow(row);
            return null;
        }).when(jdbc).query(any(PreparedStatementCreator.class), any(RowCallbackHandler.class));

        assertThrows(SQLException.class,
                () -> new ReconciliationRepository(jdbc).findIntegrityIssues(PageRequest.of(0, 1)));
    }

    @Test
    void invalidBalanceDoesNotReachBigDecimalConversionOrHideOtherAccounts() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        Connection connection = mock(Connection.class);
        AtomicReference<String> sql = new AtomicReference<>();
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            sql.set(invocation.getArgument(0));
            return mock(PreparedStatement.class);
        });
        UUID invalidId = UUID.randomUUID();
        UUID validId = UUID.randomUUID();
        ResultSet invalid = account(invalidId, false, BigDecimal.ZERO);
        when(invalid.getBigDecimal("balance")).thenThrow(new SQLException("NaN cannot be converted"));
        ResultSet valid = account(validId, true, BigDecimal.TEN);
        when(valid.getBigDecimal("balance")).thenReturn(BigDecimal.TEN);
        when(valid.getString("issue_names")).thenReturn("INVALID_ENTRY_COUNT,INVALID_OPENING_BALANCE");
        doAnswer(invocation -> {
            PreparedStatementCreator creator = invocation.getArgument(0);
            RowCallbackHandler handler = invocation.getArgument(1);
            creator.createPreparedStatement(connection);
            handler.processRow(invalid);
            handler.processRow(valid);
            return null;
        }).when(jdbc).query(any(PreparedStatementCreator.class), any(RowCallbackHandler.class));

        var snapshots = new ReconciliationRepository(jdbc).findAccountSnapshots();

        assertEquals(2, snapshots.size());
        assertEquals(invalidId, snapshots.get(0).accountId());
        assertFalse(snapshots.get(0).balanceValid());
        assertNull(snapshots.get(0).accountBalance());
        verify(invalid, never()).getBigDecimal("balance");
        assertEquals(validId, snapshots.get(1).accountId());
        assertTrue(snapshots.get(1).balanceValid());
        assertEquals(BigDecimal.TEN, snapshots.get(1).accountBalance());
        assertEquals(List.of("INVALID_ENTRY_COUNT", "INVALID_OPENING_BALANCE"),
                snapshots.get(1).accountingIssues());
        assertTrue(sql.get().contains("CASE WHEN a.balance = CAST('NaN' AS numeric) THEN NULL ELSE a.balance END"));
        assertTrue(sql.get().contains("CROSS JOIN LATERAL UNNEST(i.issue_codes)"));
    }

    private static ResultSet account(UUID id, boolean valid, BigDecimal ledgerBalance) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("id", UUID.class)).thenReturn(id);
        when(rs.getBoolean("balance_valid")).thenReturn(valid);
        when(rs.getBigDecimal("ledger_balance")).thenReturn(ledgerBalance);
        when(rs.getBoolean("currency_consistent")).thenReturn(true);
        return rs;
    }

    private static ResultSet emptyOpening(UUID journalId, UUID accountId) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("subject_id", UUID.class)).thenReturn(journalId);
        when(rs.getObject("opening_balance_account_id", UUID.class)).thenReturn(accountId);
        when(rs.getString("subject_type")).thenReturn("JOURNAL");
        when(rs.getString("journal_type")).thenReturn("OPENING_BALANCE");
        when(rs.getString("currency")).thenReturn("INR");
        when(rs.getBigDecimal("debit_total")).thenReturn(BigDecimal.ZERO);
        when(rs.getBigDecimal("credit_total")).thenReturn(BigDecimal.ZERO);
        when(rs.getString("account_ids")).thenReturn(accountId.toString());
        when(rs.getString("issue_names")).thenReturn("INVALID_ENTRY_COUNT,INVALID_OPENING_BALANCE");
        return rs;
    }
}
