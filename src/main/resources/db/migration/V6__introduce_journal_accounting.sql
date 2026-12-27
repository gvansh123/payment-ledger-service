-- Prevent posted activity from changing between the historical validation and backfill.
LOCK TABLE accounts, transfers, ledger_entries IN SHARE ROW EXCLUSIVE MODE;

ALTER TABLE transfers
    ADD COLUMN journal_transaction_id UUID;

ALTER TABLE ledger_entries
    ADD COLUMN journal_transaction_id UUID,
    ADD COLUMN general_ledger_account_id UUID;

DO $$
DECLARE
    invalid_transfer_ids TEXT;
    invalid_opening_account_ids TEXT;
BEGIN
    SELECT string_agg(invalid.id::TEXT, ', ')
    INTO invalid_transfer_ids
    FROM (
        SELECT t.id
        FROM transfers t
        LEFT JOIN ledger_entries le ON le.transfer_id = t.id
        LEFT JOIN accounts a ON a.id = le.account_id
        GROUP BY t.id, t.status, t.currency, t.amount, t.source_account_id, t.destination_account_id
        HAVING
            (
                t.status IN ('SUCCESS', 'REVERSED')
                AND (
                    COUNT(le.id) <> 2
                    OR COUNT(le.id) FILTER (
                        WHERE le.entry_type = 'DEBIT'
                          AND le.account_id IS NOT NULL
                          AND le.general_ledger_account_id IS NULL
                          AND le.account_id IS NOT DISTINCT FROM t.source_account_id
                          AND le.amount IS NOT DISTINCT FROM t.amount
                          AND le.currency IS NOT DISTINCT FROM t.currency
                          AND a.currency IS NOT DISTINCT FROM t.currency
                    ) <> 1
                    OR COUNT(le.id) FILTER (
                        WHERE le.entry_type = 'CREDIT'
                          AND le.account_id IS NOT NULL
                          AND le.general_ledger_account_id IS NULL
                          AND le.account_id IS NOT DISTINCT FROM t.destination_account_id
                          AND le.amount IS NOT DISTINCT FROM t.amount
                          AND le.currency IS NOT DISTINCT FROM t.currency
                          AND a.currency IS NOT DISTINCT FROM t.currency
                    ) <> 1
                    OR COALESCE(SUM(le.amount) FILTER (WHERE le.entry_type = 'DEBIT'), 0)
                       IS DISTINCT FROM t.amount
                    OR COALESCE(SUM(le.amount) FILTER (WHERE le.entry_type = 'CREDIT'), 0)
                       IS DISTINCT FROM t.amount
                )
            )
            OR (
                t.status IS DISTINCT FROM 'SUCCESS'
                AND t.status IS DISTINCT FROM 'REVERSED'
                AND COUNT(le.id) > 0
            )
            OR COUNT(le.id) FILTER (
                WHERE le.id IS NOT NULL
                  AND (
                      le.currency IS DISTINCT FROM t.currency
                      OR a.currency IS DISTINCT FROM t.currency
                  )
            ) > 0
    ) invalid;

    IF invalid_transfer_ids IS NOT NULL THEN
        RAISE EXCEPTION
            'V6 aborted: transfer ledger history is incomplete, unbalanced, or currency-inconsistent for transfer IDs: %',
            invalid_transfer_ids;
    END IF;

    SELECT string_agg(invalid.id::TEXT, ', ')
    INTO invalid_transfer_ids
    FROM (
        SELECT t.id
        FROM transfers t
        WHERE t.status = 'REVERSED'
          AND t.reversal_of_transfer_id IS NOT NULL
        UNION
        SELECT t.id
        FROM transfers t
        WHERE t.status = 'REVERSED'
          AND NOT EXISTS (
              SELECT 1
              FROM transfers reversal
              WHERE reversal.reversal_of_transfer_id = t.id
                AND reversal.status = 'SUCCESS'
          )
        UNION
        SELECT reversal.reversal_of_transfer_id
        FROM transfers reversal
        WHERE reversal.status = 'SUCCESS'
          AND reversal.reversal_of_transfer_id IS NOT NULL
          AND NOT EXISTS (
              SELECT 1
              FROM transfers original
              WHERE original.id = reversal.reversal_of_transfer_id
                AND original.status = 'REVERSED'
                AND original.reversal_of_transfer_id IS NULL
          )
        UNION
        SELECT reversal.reversal_of_transfer_id
        FROM transfers reversal
        WHERE reversal.status = 'SUCCESS'
          AND reversal.reversal_of_transfer_id IS NOT NULL
        GROUP BY reversal.reversal_of_transfer_id
        HAVING COUNT(*) > 1
        UNION
        SELECT reversal.reversal_of_transfer_id
        FROM transfers reversal
        JOIN transfers original ON original.id = reversal.reversal_of_transfer_id
        WHERE reversal.status = 'SUCCESS'
          AND reversal.reversal_of_transfer_id IS NOT NULL
          AND (
              original.reversal_of_transfer_id IS NOT NULL
              OR reversal.source_account_id IS DISTINCT FROM original.destination_account_id
              OR reversal.destination_account_id IS DISTINCT FROM original.source_account_id
              OR reversal.amount IS DISTINCT FROM original.amount
              OR reversal.currency IS DISTINCT FROM original.currency
          )
    ) invalid;

    IF invalid_transfer_ids IS NOT NULL THEN
        RAISE EXCEPTION
            'V6 aborted: reversal history is inconsistent or duplicated for original transfer IDs: %',
            invalid_transfer_ids;
    END IF;

    WITH ledger_totals AS (
        SELECT
            account_id,
            SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END) AS net_ledger_balance
        FROM ledger_entries
        GROUP BY account_id
    )
    SELECT string_agg(a.id::TEXT, ', ')
    INTO invalid_opening_account_ids
    FROM accounts a
    LEFT JOIN ledger_totals lt ON lt.account_id = a.id
    WHERE a.balance - COALESCE(lt.net_ledger_balance, 0) < 0;

    IF invalid_opening_account_ids IS NOT NULL THEN
        RAISE EXCEPTION
            'V6 aborted: calculated opening balance would be negative for account IDs: %',
            invalid_opening_account_ids;
    END IF;
END;
$$;

CREATE TABLE journal_transactions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    reference_id VARCHAR(128) NOT NULL,
    transaction_type VARCHAR(32) NOT NULL,
    description VARCHAR(1000),
    currency VARCHAR(3) NOT NULL,
    actor_id UUID REFERENCES users(id),
    opening_balance_account_id UUID REFERENCES accounts(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_journal_transactions_reference UNIQUE (reference_id),
    CONSTRAINT uq_journal_transactions_opening_balance_account UNIQUE (opening_balance_account_id),
    CONSTRAINT ck_journal_transactions_type
        CHECK (transaction_type IN ('OPENING_BALANCE', 'TRANSFER', 'REVERSAL')),
    CONSTRAINT ck_journal_transactions_opening_account CHECK (
        (transaction_type = 'OPENING_BALANCE' AND opening_balance_account_id IS NOT NULL)
        OR (transaction_type <> 'OPENING_BALANCE' AND opening_balance_account_id IS NULL)
    ),
    CONSTRAINT ck_journal_transactions_currency
        CHECK (currency ~ '^[A-Z]{3}$')
);

CREATE INDEX ix_journal_transactions_created_at
    ON journal_transactions(created_at DESC, id);
CREATE INDEX ix_journal_transactions_actor
    ON journal_transactions(actor_id, created_at DESC)
    WHERE actor_id IS NOT NULL;

CREATE TABLE general_ledger_accounts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    account_code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    account_type VARCHAR(16) NOT NULL,
    currency VARCHAR(3) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_general_ledger_accounts_code UNIQUE (account_code),
    CONSTRAINT ck_general_ledger_accounts_type CHECK (account_type IN ('EQUITY')),
    CONSTRAINT ck_general_ledger_accounts_currency CHECK (currency ~ '^[A-Z]{3}$')
);

CREATE INDEX ix_general_ledger_accounts_currency
    ON general_ledger_accounts(currency, active);

INSERT INTO general_ledger_accounts (account_code, name, account_type, currency)
SELECT DISTINCT
    'OPENING_BALANCE_EQUITY_' || currency,
    'Opening Balance Equity (' || currency || ')',
    'EQUITY',
    currency
FROM accounts
ORDER BY currency;

INSERT INTO journal_transactions (
    reference_id,
    transaction_type,
    description,
    currency,
    actor_id,
    opening_balance_account_id,
    created_at
)
SELECT
    CASE
        WHEN t.reversal_of_transfer_id IS NOT NULL THEN 'REVERSAL-' || t.id::TEXT
        ELSE 'TRANSFER-' || t.id::TEXT
    END,
    CASE
        WHEN t.reversal_of_transfer_id IS NOT NULL THEN 'REVERSAL'
        ELSE 'TRANSFER'
    END,
    CASE
        WHEN t.reversal_of_transfer_id IS NOT NULL THEN 'Historical reversal ' || t.reference_id
        ELSE 'Historical transfer ' || t.reference_id
    END,
    t.currency,
    t.initiated_by,
    NULL,
    t.created_at
FROM transfers t
WHERE t.status IN ('SUCCESS', 'REVERSED');

UPDATE transfers t
SET journal_transaction_id = jt.id
FROM journal_transactions jt
WHERE jt.reference_id = CASE
    WHEN t.reversal_of_transfer_id IS NOT NULL THEN 'REVERSAL-' || t.id::TEXT
    ELSE 'TRANSFER-' || t.id::TEXT
END;

CREATE OR REPLACE FUNCTION reject_ledger_entry_mutation() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'UPDATE'
       AND current_setting('app.ledger_journal_backfill', TRUE) = 'on' THEN
        RETURN NEW;
    END IF;

    RAISE EXCEPTION 'ledger_entries are immutable';
END;
$$ LANGUAGE plpgsql;

SET LOCAL app.ledger_journal_backfill = 'on';

UPDATE ledger_entries le
SET journal_transaction_id = t.journal_transaction_id
FROM transfers t
WHERE le.transfer_id = t.id
  AND t.journal_transaction_id IS NOT NULL;

SET LOCAL app.ledger_journal_backfill = 'off';

CREATE OR REPLACE FUNCTION reject_ledger_entry_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'ledger_entries are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TEMPORARY TABLE v6_opening_balance_backfill ON COMMIT DROP AS
WITH ledger_totals AS (
    SELECT
        account_id,
        SUM(CASE WHEN entry_type = 'CREDIT' THEN amount ELSE -amount END) AS net_ledger_balance
    FROM ledger_entries
    GROUP BY account_id
),
opening_balances AS (
    SELECT
        a.id AS account_id,
        a.currency,
        a.created_at,
        a.balance - COALESCE(lt.net_ledger_balance, 0) AS amount
    FROM accounts a
    LEFT JOIN ledger_totals lt ON lt.account_id = a.id
    WHERE a.balance - COALESCE(lt.net_ledger_balance, 0) > 0
)
SELECT account_id, currency, created_at, amount
FROM opening_balances;

INSERT INTO journal_transactions (
    reference_id,
    transaction_type,
    description,
    currency,
    actor_id,
    opening_balance_account_id,
    created_at
)
SELECT
    'OPENING-BALANCE-' || account_id::TEXT,
    'OPENING_BALANCE',
    'Opening balance for customer account ' || account_id::TEXT,
    currency,
    NULL,
    account_id,
    created_at
FROM v6_opening_balance_backfill;

INSERT INTO ledger_entries (
    journal_transaction_id,
    transfer_id,
    account_id,
    general_ledger_account_id,
    entry_type,
    amount,
    currency,
    created_at
)
SELECT
    jt.id,
    NULL,
    ob.account_id,
    NULL,
    'CREDIT',
    ob.amount,
    ob.currency,
    ob.created_at
FROM v6_opening_balance_backfill ob
JOIN journal_transactions jt
    ON jt.reference_id = 'OPENING-BALANCE-' || ob.account_id::TEXT;

INSERT INTO ledger_entries (
    journal_transaction_id,
    transfer_id,
    account_id,
    general_ledger_account_id,
    entry_type,
    amount,
    currency,
    created_at
)
SELECT
    jt.id,
    NULL,
    NULL,
    gla.id,
    'DEBIT',
    ob.amount,
    ob.currency,
    ob.created_at
FROM v6_opening_balance_backfill ob
JOIN journal_transactions jt
    ON jt.reference_id = 'OPENING-BALANCE-' || ob.account_id::TEXT
JOIN general_ledger_accounts gla
    ON gla.account_code = 'OPENING_BALANCE_EQUITY_' || ob.currency
   AND gla.currency = ob.currency;

ALTER TABLE transfers
    ADD CONSTRAINT fk_transfers_journal_transaction
        FOREIGN KEY (journal_transaction_id) REFERENCES journal_transactions(id),
    ADD CONSTRAINT uq_transfers_journal_transaction UNIQUE (journal_transaction_id),
    ADD CONSTRAINT uq_transfers_id_journal_transaction UNIQUE (id, journal_transaction_id),
    ADD CONSTRAINT ck_transfers_journal_by_status CHECK (
        (status IN ('SUCCESS', 'REVERSED') AND journal_transaction_id IS NOT NULL)
        OR (status NOT IN ('SUCCESS', 'REVERSED') AND journal_transaction_id IS NULL)
    );

CREATE UNIQUE INDEX uq_transfers_one_reversal_per_original
    ON transfers(reversal_of_transfer_id)
    WHERE reversal_of_transfer_id IS NOT NULL AND status = 'SUCCESS';

ALTER TABLE ledger_entries
    ALTER COLUMN journal_transaction_id SET NOT NULL,
    ALTER COLUMN transfer_id DROP NOT NULL,
    ALTER COLUMN account_id DROP NOT NULL,
    ADD CONSTRAINT fk_ledger_entries_journal_transaction
        FOREIGN KEY (journal_transaction_id) REFERENCES journal_transactions(id),
    ADD CONSTRAINT fk_ledger_entries_general_ledger_account
        FOREIGN KEY (general_ledger_account_id) REFERENCES general_ledger_accounts(id),
    ADD CONSTRAINT fk_ledger_entries_transfer_journal
        FOREIGN KEY (transfer_id, journal_transaction_id)
        REFERENCES transfers(id, journal_transaction_id),
    ADD CONSTRAINT ck_ledger_entries_exactly_one_account CHECK (
        (account_id IS NOT NULL AND general_ledger_account_id IS NULL)
        OR (account_id IS NULL AND general_ledger_account_id IS NOT NULL)
    );

CREATE INDEX ix_ledger_entries_journal
    ON ledger_entries(journal_transaction_id, entry_type);
CREATE INDEX ix_ledger_entries_general_ledger_account
    ON ledger_entries(general_ledger_account_id, created_at DESC, id)
    WHERE general_ledger_account_id IS NOT NULL;

CREATE FUNCTION prevent_customer_account_currency_change_with_ledger() RETURNS trigger AS $$
BEGIN
    IF NEW.currency IS DISTINCT FROM OLD.currency
       AND EXISTS (SELECT 1 FROM ledger_entries le WHERE le.account_id = OLD.id) THEN
        RAISE EXCEPTION 'Customer account currency cannot change after ledger entries have been posted';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION prevent_general_ledger_account_currency_change_with_ledger() RETURNS trigger AS $$
BEGIN
    IF NEW.currency IS DISTINCT FROM OLD.currency
       AND EXISTS (
           SELECT 1
           FROM ledger_entries le
           WHERE le.general_ledger_account_id = OLD.id
       ) THEN
        RAISE EXCEPTION 'General-ledger account currency cannot change after ledger entries have been posted';
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_accounts_currency_immutable_after_posting
    BEFORE UPDATE OF currency ON accounts
    FOR EACH ROW EXECUTE FUNCTION prevent_customer_account_currency_change_with_ledger();

CREATE TRIGGER trg_general_ledger_accounts_currency_immutable_after_posting
    BEFORE UPDATE OF currency ON general_ledger_accounts
    FOR EACH ROW EXECUTE FUNCTION prevent_general_ledger_account_currency_change_with_ledger();

CREATE FUNCTION prevent_posted_transfer_identity_change() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF OLD.status IN ('SUCCESS', 'REVERSED') THEN
            RAISE EXCEPTION 'Posted transfer % cannot be deleted', OLD.id;
        END IF;

        RETURN OLD;
    END IF;

    IF NEW.status = 'REVERSED'
       AND NEW.reversal_of_transfer_id IS NOT NULL THEN
        RAISE EXCEPTION 'Reversal transfer % cannot transition to REVERSED', NEW.id;
    END IF;

    IF OLD.status IN ('SUCCESS', 'REVERSED') THEN
        IF NEW.id IS DISTINCT FROM OLD.id
           OR NEW.reference_id IS DISTINCT FROM OLD.reference_id
           OR NEW.journal_transaction_id IS DISTINCT FROM OLD.journal_transaction_id
           OR NEW.source_account_id IS DISTINCT FROM OLD.source_account_id
           OR NEW.destination_account_id IS DISTINCT FROM OLD.destination_account_id
           OR NEW.amount IS DISTINCT FROM OLD.amount
           OR NEW.currency IS DISTINCT FROM OLD.currency
           OR NEW.reversal_of_transfer_id IS DISTINCT FROM OLD.reversal_of_transfer_id
           OR NEW.initiated_by IS DISTINCT FROM OLD.initiated_by
           OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
            RAISE EXCEPTION
                'Posted transfer % financial identity cannot be changed',
                OLD.id;
        END IF;

        IF OLD.status = 'REVERSED'
           AND NEW.status IS DISTINCT FROM 'REVERSED' THEN
            RAISE EXCEPTION
                'Reversed transfer % cannot transition to another status',
                OLD.id;
        END IF;

        IF OLD.status = 'SUCCESS'
           AND NEW.status IS DISTINCT FROM 'SUCCESS'
           AND NEW.status IS DISTINCT FROM 'REVERSED' THEN
            RAISE EXCEPTION
                'Successful transfer % may only remain SUCCESS or transition to REVERSED',
                OLD.id;
        END IF;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_posted_transfer_identity_immutable
    BEFORE UPDATE OR DELETE ON transfers
    FOR EACH ROW EXECUTE FUNCTION prevent_posted_transfer_identity_change();

CREATE FUNCTION validate_transfer_reversal_relationship() RETURNS trigger AS $$
DECLARE
    successful_reversal_count BIGINT;
BEGIN
    IF NEW.status = 'REVERSED' THEN
        IF NEW.reversal_of_transfer_id IS NOT NULL THEN
            RAISE EXCEPTION
                'Reversal transfer % cannot itself be REVERSED',
                NEW.id;
        END IF;

        SELECT COUNT(*)
        INTO successful_reversal_count
        FROM transfers reversal
        WHERE reversal.reversal_of_transfer_id = NEW.id
          AND reversal.status = 'SUCCESS';

        IF successful_reversal_count <> 1 THEN
            RAISE EXCEPTION
                'Reversed transfer % must have exactly one successful reversal; found %',
                NEW.id,
                successful_reversal_count;
        END IF;
    ELSIF EXISTS (
        SELECT 1
        FROM transfers reversal
        WHERE reversal.reversal_of_transfer_id = NEW.id
          AND reversal.status = 'SUCCESS'
    ) THEN
        RAISE EXCEPTION
            'Transfer % cannot leave REVERSED while it has a successful reversal',
            NEW.id;
    END IF;

    IF NEW.status = 'SUCCESS'
       AND NEW.reversal_of_transfer_id IS NOT NULL
       AND NOT EXISTS (
           SELECT 1
           FROM transfers original
           WHERE original.id = NEW.reversal_of_transfer_id
             AND original.status = 'REVERSED'
             AND original.reversal_of_transfer_id IS NULL
             AND NEW.source_account_id IS NOT DISTINCT FROM original.destination_account_id
             AND NEW.destination_account_id IS NOT DISTINCT FROM original.source_account_id
             AND NEW.amount IS NOT DISTINCT FROM original.amount
             AND NEW.currency IS NOT DISTINCT FROM original.currency
       ) THEN
        RAISE EXCEPTION
            'Successful reversal transfer % must match an existing REVERSED original transfer',
            NEW.id;
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_validate_transfer_reversal_relationship
    AFTER INSERT OR UPDATE ON transfers
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_transfer_reversal_relationship();

CREATE FUNCTION prevent_posted_journal_identity_change() RETURNS trigger AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        IF EXISTS (
            SELECT 1
            FROM ledger_entries le
            WHERE le.journal_transaction_id = OLD.id
        ) OR EXISTS (
            SELECT 1
            FROM transfers t
            WHERE t.journal_transaction_id = OLD.id
              AND t.status IN ('SUCCESS', 'REVERSED')
        ) THEN
            RAISE EXCEPTION 'Posted journal transaction % cannot be deleted', OLD.id;
        END IF;

        RETURN OLD;
    END IF;

    IF EXISTS (
        SELECT 1
        FROM ledger_entries le
        WHERE le.journal_transaction_id = OLD.id
    ) OR EXISTS (
        SELECT 1
        FROM transfers t
        WHERE t.journal_transaction_id = OLD.id
          AND t.status IN ('SUCCESS', 'REVERSED')
    ) THEN
        IF NEW.id IS DISTINCT FROM OLD.id
           OR NEW.reference_id IS DISTINCT FROM OLD.reference_id
           OR NEW.transaction_type IS DISTINCT FROM OLD.transaction_type
           OR NEW.currency IS DISTINCT FROM OLD.currency
           OR NEW.opening_balance_account_id IS DISTINCT FROM OLD.opening_balance_account_id
           OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
            RAISE EXCEPTION
                'Posted journal transaction % financial identity cannot be changed',
                OLD.id;
        END IF;
    END IF;

    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_posted_journal_identity_immutable
    BEFORE UPDATE OR DELETE ON journal_transactions
    FOR EACH ROW EXECUTE FUNCTION prevent_posted_journal_identity_change();

CREATE FUNCTION validate_journal_transaction() RETURNS trigger AS $$
DECLARE
    target_journal_id UUID;
    journal_currency VARCHAR(3);
    journal_type VARCHAR(32);
    journal_opening_balance_account_id UUID;
    journal_transfer_id UUID;
    transfer_status VARCHAR(32);
    transfer_source_account_id UUID;
    transfer_destination_account_id UUID;
    transfer_amount NUMERIC(19, 4);
    transfer_currency VARCHAR(3);
    transfer_reversal_of_id UUID;
    entry_count BIGINT;
    debit_total NUMERIC;
    credit_total NUMERIC;
    invalid_currency_count BIGINT;
    valid_transfer_debit_count BIGINT;
    valid_transfer_credit_count BIGINT;
    valid_opening_credit_count BIGINT;
    valid_opening_equity_debit_count BIGINT;
    opening_credit_amount NUMERIC(19, 4);
    opening_equity_debit_amount NUMERIC(19, 4);
BEGIN
    IF TG_TABLE_NAME = 'journal_transactions' THEN
        target_journal_id := NEW.id;
    ELSE
        target_journal_id := NEW.journal_transaction_id;
    END IF;

    SELECT
        jt.currency,
        jt.transaction_type,
        jt.opening_balance_account_id,
        t.id,
        t.status,
        t.source_account_id,
        t.destination_account_id,
        t.amount,
        t.currency,
        t.reversal_of_transfer_id
    INTO
        journal_currency,
        journal_type,
        journal_opening_balance_account_id,
        journal_transfer_id,
        transfer_status,
        transfer_source_account_id,
        transfer_destination_account_id,
        transfer_amount,
        transfer_currency,
        transfer_reversal_of_id
    FROM journal_transactions jt
    LEFT JOIN transfers t ON t.journal_transaction_id = jt.id
    WHERE jt.id = target_journal_id;

    IF NOT FOUND THEN
        RETURN NULL;
    END IF;

    IF journal_type = 'OPENING_BALANCE'
       AND journal_transfer_id IS NOT NULL THEN
        RAISE EXCEPTION
            'Opening-balance journal transaction % cannot be associated with a transfer',
            target_journal_id;
    END IF;

    IF journal_type IN ('TRANSFER', 'REVERSAL') THEN
        IF journal_transfer_id IS NULL THEN
            RAISE EXCEPTION 'Transfer journal transaction % has no associated transfer', target_journal_id;
        END IF;

        IF transfer_status IS NULL OR transfer_status NOT IN ('SUCCESS', 'REVERSED') THEN
            RAISE EXCEPTION
                'Transfer journal transaction % must be associated with a posted transfer',
                target_journal_id;
        END IF;

        IF transfer_currency IS DISTINCT FROM journal_currency THEN
            RAISE EXCEPTION 'Transfer journal transaction % does not match the transfer currency', target_journal_id;
        END IF;

        IF (journal_type = 'REVERSAL') IS DISTINCT FROM (transfer_reversal_of_id IS NOT NULL) THEN
            RAISE EXCEPTION 'Journal transaction % has a type inconsistent with its transfer', target_journal_id;
        END IF;
    END IF;

    SELECT
        COUNT(le.id),
        COALESCE(SUM(le.amount) FILTER (WHERE le.entry_type = 'DEBIT'), 0),
        COALESCE(SUM(le.amount) FILTER (WHERE le.entry_type = 'CREDIT'), 0),
        COUNT(le.id) FILTER (
            WHERE le.id IS NOT NULL
              AND (
                  le.currency IS DISTINCT FROM jt.currency
                  OR (le.account_id IS NOT NULL AND a.currency IS DISTINCT FROM jt.currency)
                  OR (le.general_ledger_account_id IS NOT NULL AND gla.currency IS DISTINCT FROM jt.currency)
                  OR (le.transfer_id IS NOT NULL AND entry_transfer.currency IS DISTINCT FROM jt.currency)
              )
        ),
        COUNT(le.id) FILTER (
            WHERE journal_type IN ('TRANSFER', 'REVERSAL')
              AND le.entry_type = 'DEBIT'
              AND le.account_id IS NOT NULL
              AND le.general_ledger_account_id IS NULL
              AND le.account_id IS NOT DISTINCT FROM transfer_source_account_id
              AND le.transfer_id IS NOT DISTINCT FROM journal_transfer_id
              AND le.journal_transaction_id IS NOT DISTINCT FROM target_journal_id
              AND le.amount IS NOT DISTINCT FROM transfer_amount
              AND le.currency IS NOT DISTINCT FROM transfer_currency
              AND entry_transfer.journal_transaction_id IS NOT DISTINCT FROM target_journal_id
        ),
        COUNT(le.id) FILTER (
            WHERE journal_type IN ('TRANSFER', 'REVERSAL')
              AND le.entry_type = 'CREDIT'
              AND le.account_id IS NOT NULL
              AND le.general_ledger_account_id IS NULL
              AND le.account_id IS NOT DISTINCT FROM transfer_destination_account_id
              AND le.transfer_id IS NOT DISTINCT FROM journal_transfer_id
              AND le.journal_transaction_id IS NOT DISTINCT FROM target_journal_id
              AND le.amount IS NOT DISTINCT FROM transfer_amount
              AND le.currency IS NOT DISTINCT FROM transfer_currency
              AND entry_transfer.journal_transaction_id IS NOT DISTINCT FROM target_journal_id
        ),
        COUNT(le.id) FILTER (
            WHERE journal_type = 'OPENING_BALANCE'
              AND le.entry_type = 'CREDIT'
              AND le.account_id IS NOT NULL
              AND le.account_id IS NOT DISTINCT FROM journal_opening_balance_account_id
              AND le.general_ledger_account_id IS NULL
              AND le.transfer_id IS NULL
              AND le.journal_transaction_id IS NOT DISTINCT FROM target_journal_id
              AND le.currency IS NOT DISTINCT FROM journal_currency
        ),
        COUNT(le.id) FILTER (
            WHERE journal_type = 'OPENING_BALANCE'
              AND le.entry_type = 'DEBIT'
              AND le.account_id IS NULL
              AND le.general_ledger_account_id IS NOT NULL
              AND gla.account_type IS NOT DISTINCT FROM 'EQUITY'
              AND le.transfer_id IS NULL
              AND le.journal_transaction_id IS NOT DISTINCT FROM target_journal_id
              AND le.currency IS NOT DISTINCT FROM journal_currency
        ),
        MAX(le.amount) FILTER (
            WHERE journal_type = 'OPENING_BALANCE'
              AND le.entry_type = 'CREDIT'
              AND le.account_id IS NOT NULL
              AND le.account_id IS NOT DISTINCT FROM journal_opening_balance_account_id
              AND le.general_ledger_account_id IS NULL
              AND le.transfer_id IS NULL
              AND le.journal_transaction_id IS NOT DISTINCT FROM target_journal_id
              AND le.currency IS NOT DISTINCT FROM journal_currency
        ),
        MAX(le.amount) FILTER (
            WHERE journal_type = 'OPENING_BALANCE'
              AND le.entry_type = 'DEBIT'
              AND le.account_id IS NULL
              AND le.general_ledger_account_id IS NOT NULL
              AND gla.account_type IS NOT DISTINCT FROM 'EQUITY'
              AND le.transfer_id IS NULL
              AND le.journal_transaction_id IS NOT DISTINCT FROM target_journal_id
              AND le.currency IS NOT DISTINCT FROM journal_currency
        )
    INTO
        entry_count,
        debit_total,
        credit_total,
        invalid_currency_count,
        valid_transfer_debit_count,
        valid_transfer_credit_count,
        valid_opening_credit_count,
        valid_opening_equity_debit_count,
        opening_credit_amount,
        opening_equity_debit_amount
    FROM journal_transactions jt
    LEFT JOIN ledger_entries le ON le.journal_transaction_id = jt.id
    LEFT JOIN accounts a ON a.id = le.account_id
    LEFT JOIN general_ledger_accounts gla ON gla.id = le.general_ledger_account_id
    LEFT JOIN transfers entry_transfer ON entry_transfer.id = le.transfer_id
    WHERE jt.id = target_journal_id
    GROUP BY jt.currency;

    IF entry_count < 2 THEN
        RAISE EXCEPTION 'Journal transaction % must contain at least two ledger entries', target_journal_id;
    END IF;

    IF entry_count <> 2 THEN
        RAISE EXCEPTION 'Journal transaction % must contain exactly two ledger entries', target_journal_id;
    END IF;

    IF invalid_currency_count > 0 THEN
        RAISE EXCEPTION 'Journal transaction % contains an entry with an inconsistent currency', target_journal_id;
    END IF;

    IF journal_type IN ('TRANSFER', 'REVERSAL')
       AND (valid_transfer_debit_count <> 1 OR valid_transfer_credit_count <> 1) THEN
        RAISE EXCEPTION
            'Transfer journal transaction % must have one source debit and one destination credit matching its transfer',
            target_journal_id;
    END IF;

    IF journal_type = 'OPENING_BALANCE' THEN
        IF valid_opening_credit_count <> 1 OR valid_opening_equity_debit_count <> 1 THEN
            RAISE EXCEPTION
                'Opening-balance journal transaction % must have one customer credit and one equity debit without a transfer',
                target_journal_id;
        END IF;

        IF opening_credit_amount IS DISTINCT FROM opening_equity_debit_amount THEN
            RAISE EXCEPTION
                'Opening-balance journal transaction % must have matching customer and equity entry amounts',
                target_journal_id;
        END IF;
    END IF;

    IF debit_total <> credit_total THEN
        RAISE EXCEPTION
            'Journal transaction % is unbalanced: debits %, credits %',
            target_journal_id,
            debit_total,
            credit_total;
    END IF;

    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_validate_journal_transaction
    AFTER INSERT OR UPDATE ON journal_transactions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_journal_transaction();

CREATE CONSTRAINT TRIGGER trg_validate_journal_entries
    AFTER INSERT OR UPDATE ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_journal_transaction();

CREATE CONSTRAINT TRIGGER trg_validate_transfer_journal
    AFTER INSERT OR UPDATE ON transfers
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_journal_transaction();
