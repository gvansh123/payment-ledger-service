ALTER TABLE ledger_entries
    ALTER COLUMN currency TYPE VARCHAR(3)
    USING TRIM(currency);

ALTER TABLE transfers
    ALTER COLUMN currency TYPE VARCHAR(3)
    USING TRIM(currency);