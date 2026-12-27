package com.portfolio.ledger.account;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Repository
public class ReconciliationRepository {
    private static final String TRANSFER_CTES = """
            WITH reversal_counts AS (
                SELECT reversal_of_transfer_id, COUNT(*) AS successful_count
                FROM transfers
                WHERE reversal_of_transfer_id IS NOT NULL AND status = 'SUCCESS'
                GROUP BY reversal_of_transfer_id
            ),
            transfer_facts AS (
                SELECT t.id AS transfer_id, t.status AS transfer_status,
                       t.source_account_id, t.destination_account_id,
                       CASE WHEN t.amount = CAST('NaN' AS numeric) THEN NULL ELSE t.amount END AS transfer_amount,
                       t.currency AS transfer_currency, t.journal_transaction_id AS transfer_journal_id,
                       j.id IS NOT NULL AS journal_present,
                       EXISTS (SELECT 1 FROM ledger_entries le WHERE le.transfer_id = t.id) AS has_entries,
                       t.reversal_of_transfer_id,
                       original.id AS original_id, original.status AS original_status,
                       original.reversal_of_transfer_id AS original_reversal_of_id,
                       original.source_account_id AS original_source_id,
                       original.destination_account_id AS original_destination_id,
                       CASE WHEN original.amount = CAST('NaN' AS numeric) THEN NULL
                            ELSE original.amount END AS original_amount,
                       original.currency AS original_currency,
                       COALESCE(own_reversals.successful_count, 0) AS own_reversal_count,
                       COALESCE(original_reversals.successful_count, 0) AS original_reversal_count
                FROM transfers t
                LEFT JOIN journal_transactions j ON j.id = t.journal_transaction_id
                LEFT JOIN transfers original ON original.id = t.reversal_of_transfer_id
                LEFT JOIN reversal_counts own_reversals ON own_reversals.reversal_of_transfer_id = t.id
                LEFT JOIN reversal_counts original_reversals
                    ON original_reversals.reversal_of_transfer_id = t.reversal_of_transfer_id
            ),
            transfer_checks AS (
                SELECT t.*, COALESCE(
                    t.transfer_status = 'SUCCESS'
                    AND t.reversal_of_transfer_id IS NOT NULL
                    AND t.original_id = t.reversal_of_transfer_id
                    AND t.original_reversal_count = 1
                    AND t.original_status = 'REVERSED'
                    AND t.original_reversal_of_id IS NULL
                    AND t.source_account_id IS NOT NULL
                    AND t.source_account_id = t.original_destination_id
                    AND t.destination_account_id IS NOT NULL
                    AND t.destination_account_id = t.original_source_id
                    AND t.transfer_amount IS NOT NULL AND t.original_amount IS NOT NULL
                    AND t.transfer_amount = t.original_amount
                    AND t.transfer_currency IS NOT NULL AND t.transfer_currency = t.original_currency,
                    FALSE) AS valid_reversal
                FROM transfer_facts t
            )
            """;

    private static final String ISSUE_CTES = TRANSFER_CTES + """
            , journal_transfers AS (
                SELECT t.*,
                       ROW_NUMBER() OVER (PARTITION BY t.transfer_journal_id ORDER BY t.transfer_id) AS transfer_rank,
                       COUNT(*) OVER (PARTITION BY t.transfer_journal_id) AS transfer_count
                FROM transfer_checks t
                WHERE t.transfer_journal_id IS NOT NULL
            ),
            journal_context AS (
                SELECT j.id AS journal_id, j.transaction_type, j.currency AS journal_currency,
                       j.opening_balance_account_id, t.*
                FROM journal_transactions j
                LEFT JOIN journal_transfers t ON t.transfer_journal_id = j.id AND t.transfer_rank = 1
            ),
            entry_stats AS (
                SELECT le.journal_transaction_id,
                       COUNT(*) AS entry_count,
                       COALESCE(SUM(le.amount) FILTER (
                           WHERE le.entry_type = 'DEBIT' AND le.currency = c.journal_currency
                             AND le.amount <> CAST('NaN' AS numeric)), 0) AS debit_total,
                       COALESCE(SUM(le.amount) FILTER (
                           WHERE le.entry_type = 'CREDIT' AND le.currency = c.journal_currency
                             AND le.amount <> CAST('NaN' AS numeric)), 0) AS credit_total,
                       COUNT(*) FILTER (
                           WHERE le.amount IS NULL OR le.amount <= 0 OR le.amount = CAST('NaN' AS numeric)
                              OR le.entry_type IS NULL OR le.entry_type NOT IN ('DEBIT', 'CREDIT')
                       ) AS invalid_amount_or_type,
                       COUNT(*) FILTER (
                           WHERE (le.account_id IS NULL) = (le.general_ledger_account_id IS NULL)
                              OR (le.account_id IS NOT NULL AND a.id IS NULL)
                              OR (le.general_ledger_account_id IS NOT NULL AND gla.id IS NULL)
                       ) AS invalid_account,
                       COUNT(*) FILTER (
                           WHERE le.currency IS DISTINCT FROM c.journal_currency
                              OR (le.account_id IS NOT NULL AND a.currency IS DISTINCT FROM c.journal_currency)
                              OR (le.general_ledger_account_id IS NOT NULL
                                  AND gla.currency IS DISTINCT FROM c.journal_currency)
                              OR (le.transfer_id IS NOT NULL
                                  AND entry_transfer.currency IS DISTINCT FROM c.journal_currency)
                       ) AS invalid_currency,
                       COUNT(*) FILTER (
                           WHERE le.transfer_id IS NOT NULL
                             AND (entry_transfer.id IS NULL
                                  OR entry_transfer.journal_transaction_id IS DISTINCT FROM c.journal_id)
                       ) AS invalid_entry_transfer,
                       COUNT(*) FILTER (
                           WHERE le.entry_type = 'DEBIT' AND le.account_id IS NOT NULL
                             AND le.general_ledger_account_id IS NULL
                             AND le.account_id IS NOT DISTINCT FROM c.source_account_id
                             AND le.transfer_id IS NOT DISTINCT FROM c.transfer_id
                             AND le.amount IS NOT DISTINCT FROM c.transfer_amount
                             AND le.currency IS NOT DISTINCT FROM c.transfer_currency
                       ) AS transfer_debits,
                       COUNT(*) FILTER (
                           WHERE le.entry_type = 'CREDIT' AND le.account_id IS NOT NULL
                             AND le.general_ledger_account_id IS NULL
                             AND le.account_id IS NOT DISTINCT FROM c.destination_account_id
                             AND le.transfer_id IS NOT DISTINCT FROM c.transfer_id
                             AND le.amount IS NOT DISTINCT FROM c.transfer_amount
                             AND le.currency IS NOT DISTINCT FROM c.transfer_currency
                       ) AS transfer_credits,
                       COUNT(*) FILTER (
                           WHERE le.entry_type = 'CREDIT' AND le.account_id IS NOT NULL
                             AND le.account_id IS NOT DISTINCT FROM c.opening_balance_account_id
                             AND le.general_ledger_account_id IS NULL AND le.transfer_id IS NULL
                             AND le.currency IS NOT DISTINCT FROM c.journal_currency
                       ) AS opening_credits,
                       COUNT(*) FILTER (
                           WHERE le.entry_type = 'DEBIT' AND le.account_id IS NULL
                             AND le.general_ledger_account_id IS NOT NULL AND gla.account_type = 'EQUITY'
                             AND le.transfer_id IS NULL AND le.currency IS NOT DISTINCT FROM c.journal_currency
                       ) AS opening_debits
                FROM ledger_entries le
                JOIN journal_context c ON c.journal_id = le.journal_transaction_id
                LEFT JOIN accounts a ON a.id = le.account_id
                LEFT JOIN general_ledger_accounts gla ON gla.id = le.general_ledger_account_id
                LEFT JOIN transfers entry_transfer ON entry_transfer.id = le.transfer_id
                GROUP BY le.journal_transaction_id
            ),
            journal_accounts AS (
                SELECT j.id AS journal_id, j.opening_balance_account_id AS account_id
                FROM journal_transactions j WHERE j.opening_balance_account_id IS NOT NULL
                UNION
                SELECT le.journal_transaction_id, le.account_id
                FROM ledger_entries le WHERE le.account_id IS NOT NULL
                UNION
                SELECT t.journal_transaction_id, t.source_account_id
                FROM transfers t WHERE t.journal_transaction_id IS NOT NULL
                UNION
                SELECT t.journal_transaction_id, t.destination_account_id
                FROM transfers t WHERE t.journal_transaction_id IS NOT NULL
                UNION
                SELECT le.journal_transaction_id, t.source_account_id
                FROM ledger_entries le JOIN transfers t ON t.id = le.transfer_id
                UNION
                SELECT le.journal_transaction_id, t.destination_account_id
                FROM ledger_entries le JOIN transfers t ON t.id = le.transfer_id
            ),
            account_ids AS (
                SELECT journal_id,
                       STRING_AGG(DISTINCT CAST(account_id AS text), ',' ORDER BY CAST(account_id AS text)) AS ids
                FROM journal_accounts WHERE account_id IS NOT NULL
                GROUP BY journal_id
            ),
            journal_facts AS (
                SELECT c.*, COALESCE(s.entry_count, 0) AS entry_count,
                       COALESCE(s.debit_total, 0) AS debit_total, COALESCE(s.credit_total, 0) AS credit_total,
                       COALESCE(s.invalid_amount_or_type, 0) AS invalid_amount_or_type,
                       COALESCE(s.invalid_account, 0) AS invalid_account,
                       COALESCE(s.invalid_currency, 0) AS invalid_currency,
                       COALESCE(s.invalid_entry_transfer, 0) AS invalid_entry_transfer,
                       COALESCE(s.transfer_debits, 0) AS transfer_debits,
                       COALESCE(s.transfer_credits, 0) AS transfer_credits,
                       COALESCE(s.opening_credits, 0) AS opening_credits,
                       COALESCE(s.opening_debits, 0) AS opening_debits, a.ids AS account_ids
                FROM journal_context c
                LEFT JOIN entry_stats s ON s.journal_transaction_id = c.journal_id
                LEFT JOIN account_ids a ON a.journal_id = c.journal_id
            ),
            classified_journals AS (
                SELECT j.*, ARRAY_REMOVE(ARRAY[
                    CASE WHEN entry_count <> 2 THEN 'INVALID_ENTRY_COUNT' END,
                    CASE WHEN debit_total <> credit_total THEN 'UNBALANCED' END,
                    CASE WHEN invalid_amount_or_type > 0 THEN 'INVALID_AMOUNT_OR_ENTRY_TYPE' END,
                    CASE WHEN invalid_account > 0 THEN 'INVALID_ACCOUNT_REFERENCE' END,
                    CASE WHEN invalid_currency > 0 OR journal_currency IS NULL
                              OR journal_currency !~ '^[A-Z]{3}$'
                              OR (transfer_id IS NOT NULL
                                  AND journal_currency IS DISTINCT FROM transfer_currency)
                         THEN 'CURRENCY_MISMATCH' END,
                    CASE WHEN invalid_entry_transfer > 0 THEN 'INVALID_ENTRY_TRANSFER' END,
                    CASE WHEN transaction_type IN ('TRANSFER', 'REVERSAL')
                              AND (COALESCE(transfer_count, 0) <> 1 OR transfer_id IS NULL
                                   OR NOT COALESCE(transfer_status IN ('SUCCESS', 'REVERSED'), FALSE)
                                   OR opening_balance_account_id IS NOT NULL)
                         THEN 'INVALID_TRANSFER_ASSOCIATION' END,
                    CASE WHEN transaction_type IN ('TRANSFER', 'REVERSAL')
                              AND (transfer_debits <> 1 OR transfer_credits <> 1)
                         THEN 'INVALID_TRANSFER_ENTRIES' END,
                    CASE WHEN transaction_type = 'TRANSFER' AND transfer_id IS NOT NULL
                              AND reversal_of_transfer_id IS NOT NULL
                         THEN 'INVALID_TRANSFER_TYPE' END,
                    CASE WHEN transaction_type = 'REVERSAL' AND NOT COALESCE(valid_reversal, FALSE)
                         THEN 'INVALID_REVERSAL' END,
                    CASE WHEN transaction_type = 'OPENING_BALANCE'
                              AND (opening_balance_account_id IS NULL OR COALESCE(transfer_count, 0) <> 0
                                   OR opening_credits <> 1 OR opening_debits <> 1 OR debit_total <> credit_total)
                         THEN 'INVALID_OPENING_BALANCE' END,
                    CASE WHEN transaction_type IS NULL
                              OR transaction_type NOT IN ('TRANSFER', 'REVERSAL', 'OPENING_BALANCE')
                         THEN 'INVALID_JOURNAL_TYPE' END
                ], NULL) AS issue_codes
                FROM journal_facts j
            ),
            classified_transfers AS (
                SELECT t.*, ARRAY_REMOVE(ARRAY[
                    CASE WHEN transfer_amount IS NULL OR transfer_amount <= 0
                         THEN 'INVALID_TRANSFER_AMOUNT' END,
                    CASE WHEN transfer_status IN ('SUCCESS', 'REVERSED') AND NOT journal_present
                         THEN 'MISSING_POSTED_JOURNAL' END,
                    CASE WHEN NOT COALESCE(transfer_status IN ('SUCCESS', 'REVERSED'), FALSE)
                              AND (transfer_journal_id IS NOT NULL OR has_entries)
                         THEN 'NON_POSTED_FINANCIAL_HISTORY' END,
                    CASE WHEN transfer_status = 'REVERSED'
                              AND (reversal_of_transfer_id IS NOT NULL OR own_reversal_count <> 1)
                         THEN 'INVALID_REVERSED_TRANSFER' END,
                    CASE WHEN transfer_status = 'SUCCESS' AND reversal_of_transfer_id IS NOT NULL
                              AND NOT valid_reversal THEN 'INVALID_REVERSAL' END
                ], NULL) AS issue_codes
                FROM transfer_checks t
            ),
            issue_rows AS (
                SELECT 0 AS sort_rank, 'JOURNAL' AS subject_type, journal_id AS subject_id,
                       transaction_type AS journal_type, journal_currency AS currency,
                       entry_count, debit_total, credit_total, account_ids, issue_codes
                FROM classified_journals WHERE CARDINALITY(issue_codes) > 0
                UNION ALL
                SELECT 1, 'LEDGER_ENTRY', le.id, NULL, NULL, NULL, NULL, NULL,
                       ARRAY_TO_STRING(ARRAY(
                           SELECT DISTINCT id FROM UNNEST(ARRAY[
                               le.account_id, t.source_account_id, t.destination_account_id
                           ]) AS ids(id) WHERE id IS NOT NULL ORDER BY id
                       ), ','), ARRAY['MISSING_JOURNAL']::text[]
                FROM ledger_entries le
                LEFT JOIN journal_transactions j ON j.id = le.journal_transaction_id
                LEFT JOIN transfers t ON t.id = le.transfer_id
                WHERE j.id IS NULL
                UNION ALL
                SELECT 2, 'TRANSFER', transfer_id, NULL, transfer_currency, NULL, NULL, NULL,
                       ARRAY_TO_STRING(ARRAY(
                           SELECT DISTINCT id FROM UNNEST(ARRAY[
                               source_account_id, destination_account_id, original_source_id, original_destination_id
                           ]) AS ids(id) WHERE id IS NOT NULL ORDER BY id
                       ), ','), issue_codes
                FROM classified_transfers WHERE CARDINALITY(issue_codes) > 0
            )
            """;

    private static final String ISSUE_PAGE_QUERY = ISSUE_CTES + """
            SELECT totals.total_count, page.*, ARRAY_TO_STRING(page.issue_codes, ',') AS issue_names,
                   j.opening_balance_account_id, j.transfer_count, j.invalid_amount_or_type,
                   j.invalid_account, j.invalid_currency, j.invalid_entry_transfer, j.transfer_debits,
                   j.transfer_credits, j.opening_credits, j.opening_debits,
                   COALESCE(j.transfer_id, t.transfer_id) AS transfer_id,
                   COALESCE(j.transfer_status, t.transfer_status) AS transfer_status,
                   COALESCE(j.source_account_id, t.source_account_id) AS source_account_id,
                   COALESCE(j.destination_account_id, t.destination_account_id) AS destination_account_id,
                   COALESCE(j.transfer_amount, t.transfer_amount) AS transfer_amount,
                   COALESCE(j.transfer_currency, t.transfer_currency) AS transfer_currency,
                   COALESCE(j.transfer_journal_id, t.transfer_journal_id) AS transfer_journal_id,
                   COALESCE(j.journal_present, t.journal_present) AS journal_present,
                   COALESCE(j.has_entries, t.has_entries) AS has_entries,
                   COALESCE(j.reversal_of_transfer_id, t.reversal_of_transfer_id) AS reversal_of_transfer_id,
                   COALESCE(j.original_id, t.original_id) AS original_id,
                   COALESCE(j.original_status, t.original_status) AS original_status,
                   COALESCE(j.original_reversal_of_id, t.original_reversal_of_id) AS original_reversal_of_id,
                   COALESCE(j.original_source_id, t.original_source_id) AS original_source_id,
                   COALESCE(j.original_destination_id, t.original_destination_id) AS original_destination_id,
                   COALESCE(j.original_amount, t.original_amount) AS original_amount,
                   COALESCE(j.original_currency, t.original_currency) AS original_currency,
                   COALESCE(j.own_reversal_count, t.own_reversal_count) AS own_reversal_count,
                   COALESCE(j.original_reversal_count, t.original_reversal_count) AS original_reversal_count
            FROM (SELECT COUNT(*) AS total_count FROM issue_rows) totals
            LEFT JOIN LATERAL (
                SELECT * FROM issue_rows ORDER BY sort_rank, subject_id LIMIT ? OFFSET ?
            ) page ON TRUE
            LEFT JOIN classified_journals j ON page.subject_type = 'JOURNAL' AND j.journal_id = page.subject_id
            LEFT JOIN transfer_checks t ON page.subject_type = 'TRANSFER' AND t.transfer_id = page.subject_id
            ORDER BY page.sort_rank, page.subject_id
            """;

    private static final String ACCOUNT_QUERY = ISSUE_CTES + """
            , account_issues AS (
                SELECT CAST(account_id AS uuid) AS account_id,
                       STRING_AGG(DISTINCT issue, ',' ORDER BY issue) AS issue_names
                FROM issue_rows i
                CROSS JOIN LATERAL UNNEST(STRING_TO_ARRAY(i.account_ids, ',')) AS accounts(account_id)
                CROSS JOIN LATERAL UNNEST(i.issue_codes) AS codes(issue)
                GROUP BY CAST(account_id AS uuid)
            ),
            account_balances AS (
                SELECT a.id,
                       CASE WHEN a.balance = CAST('NaN' AS numeric) THEN NULL ELSE a.balance END AS balance,
                       a.balance IS NOT NULL AND a.balance <> CAST('NaN' AS numeric) AS balance_valid,
                       COALESCE(SUM(CASE
                           WHEN le.currency = a.currency AND le.entry_type = 'CREDIT'
                                AND le.amount <> CAST('NaN' AS numeric) THEN le.amount
                           WHEN le.currency = a.currency AND le.entry_type = 'DEBIT'
                                AND le.amount <> CAST('NaN' AS numeric) THEN -le.amount
                           ELSE 0 END), 0) AS ledger_balance,
                       COUNT(le.id) FILTER (WHERE le.currency IS DISTINCT FROM a.currency) = 0 AS currency_consistent
                FROM accounts a
                LEFT JOIN ledger_entries le ON le.account_id = a.id
                GROUP BY a.id, a.balance
            )
            SELECT a.*, i.issue_names FROM account_balances a
            LEFT JOIN account_issues i ON i.account_id = a.id
            ORDER BY a.id
            """;

    private final JdbcTemplate jdbcTemplate;

    public ReconciliationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<AccountSnapshot> findAccountSnapshots() {
        List<AccountSnapshot> accounts = new ArrayList<>();
        stream(ACCOUNT_QUERY, rs -> {
            UUID id = rs.getObject("id", UUID.class);
            boolean balanceValid = rs.getBoolean("balance_valid");
            BigDecimal balance = balanceValid ? rs.getBigDecimal("balance") : null;
            if (balanceValid && balance == null) {
                throw new SQLException("Valid account balance is missing for account " + id);
            }
            accounts.add(new AccountSnapshot(id, balance, balanceValid, rs.getBigDecimal("ledger_balance"),
                    rs.getBoolean("currency_consistent"), names(rs.getString("issue_names"))));
        });
        return accounts;
    }

    public Page<IntegrityIssue> findIntegrityIssues(Pageable pageable) {
        List<IntegrityIssue> page = new ArrayList<>();
        long[] count = {-1};
        jdbcTemplate.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(ISSUE_PAGE_QUERY);
            statement.setInt(1, pageable.getPageSize());
            statement.setLong(2, pageable.getOffset());
            return statement;
        }, (RowCallbackHandler) rs -> {
            count[0] = rs.getLong("total_count");
            UUID subjectId = rs.getObject("subject_id", UUID.class);
            if (subjectId != null) {
                page.add(issue(rs, subjectId));
            }
        });
        if (count[0] < 0) {
            throw new IllegalStateException("Issue query did not return a total count");
        }
        return new PageImpl<>(page, pageable, count[0]);
    }

    private IntegrityIssue issue(ResultSet rs, UUID subjectId) throws SQLException {
        String subjectType = rs.getString("subject_type");
        String journalType = rs.getString("journal_type");
        String currency = rs.getString("currency");
        List<String> issues = names(rs.getString("issue_names"));
        Long entryCount = null;
        BigDecimal debits = null;
        BigDecimal credits = null;
        List<String> validatedIssues;
        if ("JOURNAL".equals(subjectType)) {
            var entries = new JournalIntegrityValidator.EntryStats(
                    rs.getLong("entry_count"), rs.getBigDecimal("debit_total"), rs.getBigDecimal("credit_total"),
                    rs.getLong("invalid_amount_or_type") > 0, rs.getLong("invalid_account") > 0,
                    rs.getLong("invalid_currency") > 0, rs.getLong("invalid_entry_transfer") > 0,
                    rs.getLong("transfer_debits"), rs.getLong("transfer_credits"),
                    rs.getLong("opening_credits"), rs.getLong("opening_debits"));
            var journal = new JournalIntegrityValidator.JournalFact(
                    subjectId, journalType, currency, rs.getObject("opening_balance_account_id", UUID.class),
                    rs.getLong("transfer_count"), transferFact(rs), entries);
            validatedIssues = JournalIntegrityValidator.journalIssues(journal);
            entryCount = entries.count();
            debits = entries.debits();
            credits = entries.credits();
        } else if ("TRANSFER".equals(subjectType)) {
            var transfer = transferFact(rs);
            if (transfer == null) {
                throw new SQLException("Missing transfer facts for issue " + subjectId);
            }
            validatedIssues = JournalIntegrityValidator.transferIssues(transfer);
        } else if ("LEDGER_ENTRY".equals(subjectType)) {
            validatedIssues = List.of("MISSING_JOURNAL");
        } else {
            throw new SQLException("Unknown integrity issue subject type: " + subjectType);
        }
        // Check the bounded page against the existing rules to surface SQL classification drift.
        if (!issues.equals(validatedIssues)) {
            throw new SQLException("Inconsistent integrity issue classification for " + subjectType + " " + subjectId);
        }
        return new IntegrityIssue(subjectType, subjectId, journalType, currency, entryCount, debits, credits,
                ids(rs.getString("account_ids")), issues);
    }

    private JournalIntegrityValidator.TransferFact transferFact(ResultSet rs) throws SQLException {
        UUID id = rs.getObject("transfer_id", UUID.class);
        if (id == null) {
            return null;
        }
        UUID originalId = rs.getObject("original_id", UUID.class);
        var original = originalId == null ? null : new JournalIntegrityValidator.OriginalFact(
                originalId, rs.getString("original_status"), rs.getObject("original_reversal_of_id", UUID.class),
                rs.getObject("original_source_id", UUID.class), rs.getObject("original_destination_id", UUID.class),
                rs.getBigDecimal("original_amount"), rs.getString("original_currency"));
        return new JournalIntegrityValidator.TransferFact(
                id, rs.getString("transfer_status"), rs.getObject("source_account_id", UUID.class),
                rs.getObject("destination_account_id", UUID.class), rs.getBigDecimal("transfer_amount"),
                rs.getString("transfer_currency"), rs.getObject("transfer_journal_id", UUID.class),
                rs.getBoolean("journal_present"), rs.getBoolean("has_entries"),
                rs.getObject("reversal_of_transfer_id", UUID.class), original,
                rs.getLong("own_reversal_count"), rs.getLong("original_reversal_count"));
    }

    private void stream(String sql, RowCallbackHandler handler) {
        jdbcTemplate.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(sql);
            statement.setFetchSize(256);
            return statement;
        }, handler);
    }

    private static List<UUID> ids(String value) {
        return value == null || value.isEmpty()
                ? List.of() : Arrays.stream(value.split(",")).map(UUID::fromString).toList();
    }

    private static List<String> names(String value) {
        return value == null || value.isEmpty() ? List.of() : List.of(value.split(","));
    }

    public record AccountSnapshot(
            UUID accountId, BigDecimal accountBalance, boolean balanceValid, BigDecimal ledgerBalance,
            boolean currencyConsistent, List<String> accountingIssues) {
    }

    public record IntegrityIssue(
            String subjectType, UUID subjectId, String journalType, String currency,
            Long entryCount, BigDecimal debitTotal, BigDecimal creditTotal,
            List<UUID> accountIds, List<String> issues) {
    }
}
