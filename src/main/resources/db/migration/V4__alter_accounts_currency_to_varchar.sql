ALTER TABLE accounts
    ALTER COLUMN currency TYPE VARCHAR(3)
    USING TRIM(currency);