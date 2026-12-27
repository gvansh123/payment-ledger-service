# Payment Ledger Service

Java 21 / Spring Boot 3 backend for authenticated accounts and internal transfers. Transfers update both account projections and append balanced debit/credit ledger entries in one PostgreSQL transaction. Idempotency, pessimistic locking, immutable ledger storage, audit events, and reconciliation are part of the service boundary.

## Architecture

```mermaid
flowchart LR
    Client --> Security[JWT Security Filter]
    Security --> Controllers[REST Controllers]
    Controllers --> Services[Auth / Account / Transfer Services]
    Services --> Idempotency[(Idempotency Records)]
    Services --> Accounts[(Accounts)]
    Services --> Transfers[(Transfers)]
    Services --> Ledger[(Immutable Ledger Entries)]
    Services --> Audit[(Audit Logs)]
    Idempotency --> PostgreSQL[(PostgreSQL)]
    Accounts --> PostgreSQL
    Transfers --> PostgreSQL
    Ledger --> PostgreSQL
    Audit --> PostgreSQL
```

Services own authorization and transaction boundaries. Transfer posting locks source and destination account rows in ascending UUID order, updates balances, writes one debit and one credit, saves the idempotent response, and records the audit event as a single transaction. PostgreSQL rejects updates/deletes to ledger entries.

## Requirements

- Java 21
- Maven 3.9+
- PostgreSQL 16 or newer

## Local setup

1. Copy `.env.example` to `.env`, then set a local database password and a valid JWT key. Generate a 32-byte signing key in PowerShell:

   ```powershell
   $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
   $bytes = New-Object byte[] 32
   $rng.GetBytes($bytes)
   [Convert]::ToBase64String($bytes)
   ```

2. Install and start PostgreSQL locally, then create the application's database and role. For example, connect as a PostgreSQL administrator and run:

   ```sql
   CREATE ROLE payment_ledger_local LOGIN PASSWORD 'replace-with-a-local-password';
   CREATE DATABASE payment_ledger OWNER payment_ledger_local;
   ```

3. Set the application environment variables in the shell where Maven will run:

   ```powershell
   $env:DATABASE_URL = "jdbc:postgresql://localhost:5432/payment_ledger"
   $env:DATABASE_USERNAME = "payment_ledger_local"
   $env:DATABASE_PASSWORD = "<your-local-database-password>"
   $env:JWT_SECRET = "<base64-encoded-32-byte-key>"
   $env:JWT_EXPIRATION = "PT15M"
   mvn spring-boot:run
   ```

Flyway applies migrations at startup. Hibernate is configured to validate the schema rather than create or mutate it. The signing key and database credentials have no application defaults; do not use local values in production.

Swagger UI is available at [http://localhost:8080/swagger-ui.html](http://localhost:8080/swagger-ui.html), and the OpenAPI document is at `/v3/api-docs`.

## API

All routes use the `/api/v1` prefix. Registration and login are public; other routes require `Authorization: Bearer <access-token>`.

| Method | Route | Access |
| --- | --- | --- |
| `POST` | `/auth/register` | Public; always creates a `CUSTOMER` |
| `POST` | `/auth/login` | Public |
| `POST` | `/accounts` | Authenticated |
| `GET` | `/accounts` | Own accounts; admins see all |
| `GET` | `/accounts/{id}` | Owner or admin; accepts UUID or account number |
| `GET` | `/accounts/{id}/statement?page=0&size=20` | Owner or admin |
| `POST` | `/transfers` | Account owner; requires `Idempotency-Key` |
| `GET` | `/transfers?page=0&size=20` | Own transfers; admins see all |
| `GET` | `/transfers/{id}` | Transfer participant or admin |
| `POST` | `/transfers/{id}/reverse` | Admin only |
| `POST` | `/admin/accounts/{accountId}/opening-balance` | Admin only; UUID and `Idempotency-Key` required |
| `GET` | `/admin/reconciliation` | Admin only |
| `GET` | `/admin/reconciliation/journals?page=0&size=20` | Admin only; journal-integrity issues |

Account statements are ordered by entry creation time descending, then entry ID descending.
Their existing fields are unchanged; `transferId` is null for non-transfer entries. Journal
references are exposed without internal descriptions. Example page content:

```json
{
  "id": "11111111-1111-1111-1111-111111111111",
  "transferId": null,
  "entryType": "CREDIT",
  "amount": 100.0000,
  "currency": "INR",
  "createdAt": "2026-01-01T00:00:00Z",
  "journalTransactionId": "22222222-2222-2222-2222-222222222222",
  "journalTransactionType": "OPENING_BALANCE",
  "journalReference": "OPENING-BALANCE-example",
  "customerAccountId": "33333333-3333-3333-3333-333333333333"
}
```

The existing reconciliation endpoint still returns an array. `reconciled` requires a
valid stored balance equal to the customer ledger balance and consistent entry currencies.
This tightens the previous numeric-only result: an account with entries in another currency
is no longer reconciled even when its same-currency balance matches. `accountingIntegrity`
and `currencyConsistent` remain separate indicators:

```json
[
  {
    "accountId": "33333333-3333-3333-3333-333333333333",
    "accountBalance": 100.0000,
    "ledgerBalance": 100.0000,
    "reconciled": true,
    "currencyConsistent": true,
    "accountingIntegrity": true,
    "reconciliationIssues": []
  }
]
```

Only finite entries in the account's currency contribute to `ledgerBalance`; a PostgreSQL
numeric `NaN` is excluded and reported as invalid. If another currency is present,
`reconciled`, `currencyConsistent` and `accountingIntegrity` are false, even if the numeric
comparison is true. Amounts in different currencies are never added together. An account
whose stored balance is PostgreSQL numeric `NaN` has `accountBalance: null`, `reconciled: false`,
`accountingIntegrity: false`, and an `INVALID_ACCOUNT_BALANCE` reconciliation issue.

The journal endpoint returns a Spring `Page` of affected subjects. For example, its
`content` can contain:

```json
{
  "subjectType": "JOURNAL",
  "subjectId": "22222222-2222-2222-2222-222222222222",
  "journalType": "TRANSFER",
  "currency": "INR",
  "entryCount": 2,
  "debitTotal": 25.0000,
  "creditTotal": 20.0000,
  "accountIds": ["33333333-3333-3333-3333-333333333333"],
  "issues": ["UNBALANCED", "INVALID_TRANSFER_ENTRIES"]
}
```

Subjects can also be `TRANSFER` or `LEDGER_ENTRY` when an issue is not attributable to
a journal. Totals include only entries in the journal currency; a currency mismatch is
reported separately. Issue classification, ordering, pagination and total counting run
in SQL; Java rechecks the returned page against the journal validation rules. Pages are
bounded to 100 records, but classification and counting can still scan persisted data.
Reads are performed in a
read-only repeatable-read transaction when the service starts the transaction. Separate
page requests can observe different snapshots. Reconciliation reports discrepancies; it
does not repair records or prove that an entirely absent business event occurred.

Example transfer:

```http
POST /api/v1/transfers
Authorization: Bearer <access-token>
Idempotency-Key: payment-2026-001
Content-Type: application/json

{
  "sourceAccountId": "ACC1001",
  "destinationAccountId": "ACC1002",
  "amount": 5000.0000,
  "currency": "INR"
}
```

Money uses `NUMERIC(19,4)` / `BigDecimal`. Amounts must be positive and have no more than four fractional digits. Passwords must be at least 12 characters and fit BCrypt's 72-byte input limit. Repeating a completed request with the same user, operation, key, and payload returns the stored status/body; a different payload with that key is rejected. Idempotency keys expire after 30 days and are removed lazily when the same scope/key is used again.

Administrators can initialize an eligible account exactly once:

```http
POST /api/v1/admin/accounts/33333333-3333-3333-3333-333333333333/opening-balance
Authorization: Bearer <admin-access-token>
Idempotency-Key: initial-balance-001
Content-Type: application/json

{"amount": 100.0000}
```

The `201` response contains `accountId`, `journalTransactionId`, `amount`, `currency` and
`balance`. Currency comes only from the account. The amount must be positive, with at most
15 integer and four fractional digits; zero is rejected without creating a journal.
Only active accounts with finite zero balance and no opening journal, ledger entries, or
transfer history are eligible. This is an initialization operation, not a deposit or
balance-repair API. Registration and ordinary account creation still start at zero.
An opening posts a debit to `OPENING_BALANCE_EQUITY_<CURRENCY>` and an equal customer credit.
The equity account is provisioned or reused atomically; incorrect existing metadata causes
a conflict. The account lock, journal, entries, balance, audit event and idempotency response
commit together. Same-key/same-payload retries replay the committed response; different
payloads conflict. Once the key expires, the account's existing journal still prevents
another opening. The facade rejects callers with an ambient transaction.

If an opening races with a transfer, the transfer can encounter an optimistic-lock
failure after reading an account but before acquiring its lock. That transfer transaction
rolls back; it does not partially post. The existing transfer workflow does not
automatically retry or map that optimistic-lock failure to a dedicated retryable status.
Once the failure is confirmed, retry the transfer with the same idempotency key.

## Database and financial constraints

- V1 creates users/accounts; V2 creates transfers, ledger entries, and idempotency records; V3 creates audit logs and a database trigger that prevents ledger updates/deletes.
- Transfer data and both ledger legs commit or roll back together.
- Both account locks are acquired in ascending UUID order to reduce deadlocks.
- Reversals are new compensating transfers; original ledger entries are preserved. A reversal is rejected if the original recipient no longer has the funds available.
- Registration never accepts a client-supplied role. Provision `ADMIN` users through a controlled database/operator process.
- Account creation starts at zero; an administrator may initialize eligible accounts once.
  There is no deposit/top-up API. A production deployment must define and audit an external
  funding/settlement integration for subsequent funding.

## Tests

Run the unit tests and PostgreSQL acceptance suite:

```powershell
mvn clean test
```

The PostgreSQL acceptance suite covers idempotency retries/conflicts, concurrent overspending, rollback, reversals, authorization, and reconciliation. It runs against a separately installed PostgreSQL instance when the following test-only environment variables are set:

```powershell
$env:PAYMENT_LEDGER_TEST_DATABASE_URL = "jdbc:postgresql://localhost:5432/payment_ledger_v6_test"
$env:PAYMENT_LEDGER_TEST_DATABASE_USERNAME = "payment_ledger_test"
$env:PAYMENT_LEDGER_TEST_DATABASE_PASSWORD = "<test-database-password>"
mvn clean test
```

Create a fresh, dedicated disposable `payment_ledger_v6_test` database owned by the test user
for each complete run. Provision and dispose of it outside the test code. Flyway applies
the migrations once to the fresh database; tests retain their uniquely owned fixtures rather than
truncating tables or deleting posted records. The suite verifies the database is empty on
first use and validates the database and user on each borrowed connection. Run the integration
suite in one test JVM; a separate JVM requires a newly provisioned database. When
`PAYMENT_LEDGER_TEST_DATABASE_URL` is unset, the PostgreSQL tests are explicitly skipped.
The two integration classes execute sequentially under a shared JUnit resource lock even if
JUnit parallel execution is enabled. Do not run another test JVM or process against that
database concurrently. Each suite invocation, including a rerun in the same JVM, requires
a newly provisioned database.
