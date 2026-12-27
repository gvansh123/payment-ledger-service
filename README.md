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

The application endpoints below use the `/api/v1` prefix. Registration and login are public;
all others require `Authorization: Bearer <access-token>`. Swagger UI and `/v3/api-docs`
are also public. `CUSTOMER` is the only role created by registration.

| Method and path | Access | Request | Success | Important errors |
| --- | --- | --- | --- | --- |
| `POST /auth/register` | Public | Email and password | `201` auth response | `400`, `409 EMAIL_ALREADY_REGISTERED` |
| `POST /auth/login` | Public | Email and password | `200` auth response | `400`, `401 INVALID_CREDENTIALS` |
| `POST /accounts` | Authenticated | Currency | `201` account | `400`, `401`, `404 USER_NOT_FOUND` |
| `GET /accounts` | Authenticated | None | `200` account array; own or all for admin | `401` |
| `GET /accounts/{id}` | Owner or admin | UUID or account number | `200` account | `401`, `403 ACCOUNT_ACCESS_DENIED`, `404 ACCOUNT_NOT_FOUND` |
| `GET /accounts/{id}/statement` | Owner or admin | UUID or account number; `page`, `size` | `200` statement page | `400`, `401`, `403`, `404` |
| `POST /transfers` | Authenticated source owner | Transfer body and `Idempotency-Key` | `201` transfer or replay | `400`, `401`, `403`, `404`, `409`, `503` |
| `GET /transfers` | Authenticated | `page`, `size` | `200` page; participant's transfers or all for admin | `400`, `401` |
| `GET /transfers/{id}` | Participant or admin | Transfer UUID | `200` transfer | `400`, `401`, `403 TRANSFER_ACCESS_DENIED`, `404 TRANSFER_NOT_FOUND` |
| `POST /transfers/{id}/reverse` | Admin | Transfer UUID; no body | `201` compensating transfer | `400`, `401`, `403`, `404`, `409` |
| `POST /admin/accounts/{accountId}/opening-balance` | Admin | Account UUID, amount and `Idempotency-Key` | `201` opening or replay | `400`, `401`, `403`, `404`, `409`, `503` |
| `GET /admin/reconciliation` | Admin | None | `200` account reconciliation array | `401`, `403` |
| `GET /admin/reconciliation/journals` | Admin | `page`, `size` | `200` integrity issue page | `400`, `401`, `403` |

Page parameters default to `page=0` and `size=20`; pages are zero-based, and size must
be 1–100. Transfer lists and account statements also require `page * size <= 2147483647`
because their JPA queries use integer offsets. Journal reconciliation uses a long offset.
An invalid range returns `400 INVALID_PAGE_REQUEST`; malformed numbers return
`400 VALIDATION_FAILED`.

Request bodies must be JSON. Currency is exactly three ASCII letters, case-insensitive
on input and uppercase in stored responses. Transfer and opening amounts are positive,
with at most 15 integer and four fractional digits. Monetary responses use JSON numbers;
parse them with decimal-capable clients. Timestamps are ISO-8601 instants in UTC.

Both idempotent POST endpoints require a nonblank `Idempotency-Key` of at most 255
UTF-16 code units; surrounding ASCII whitespace is trimmed. Keys are scoped by user and operation.
The same key and canonical payload replay the stored status and response; a different
payload returns `409 IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD`. Keys expire after
30 days and are removed lazily when the same scope/key is used again. A reservation is
unexpired only while `expires_at` is strictly later than the final replay decision; if it expires
between reservation conflict and replay resolution, or exactly at that decision, the request returns
`409 IDEMPOTENCY_RECORD_EXPIRED` without automatically retrying. The opening journal
still prevents another opening after expiry. Transfer response amounts retain their numeric
precision on replay, but stored JSON may omit trailing decimal zeros.
New transfer responses use UTC instants rounded to PostgreSQL's microsecond precision.
Historical responses may retain nanoseconds and remain replayable when their timestamp,
rounded or truncated to microseconds, matches the persisted transfer timestamp. Digits
below a microsecond cannot be independently verified against PostgreSQL; alterations
within that precision may therefore go undetected.
Reversal is not an idempotent-key endpoint; reversing an already reversed transfer returns
`409 TRANSFER_NOT_REVERSIBLE`.

Controller and security errors use `application/problem+json`. Domain errors retain their
existing codes; malformed input uses `VALIDATION_FAILED`, unauthenticated requests use
`UNAUTHENTICATED`, and security access denials use `ACCESS_DENIED`. Unexpected controller
errors return `500 INTERNAL_ERROR` without exception or database details. Optimistic-lock
failures also return `500 INTERNAL_ERROR` because the exception handler cannot reliably
establish that the complete transaction rolled back. The current architecture has no
reliable rollback-outcome evidence available to the exception handler, so it cannot
return `409 CONCURRENT_MODIFICATION` even for a genuine conflict whose rollback occurred.
An unavailable authentication database or transaction manager returns
`503 AUTHENTICATION_SERVICE_UNAVAILABLE`; other authentication lookup failures return
`500 INTERNAL_ERROR`. For example:

```json
{"type":"about:blank","title":"Bad Request","status":400,"detail":"Request validation failed",
 "instance":"/api/v1/transfers","code":"VALIDATION_FAILED","path":"/api/v1/transfers"}
```

Compatibility notes: security errors now include `code` and `path`; missing or malformed
inputs that previously had an empty/default response now use the validation problem above.
Unrepresentable JPA page offsets now return `400` rather than failing during execution.
Malformed or semantically invalid stored transfer and opening responses fail with `500`
instead of replaying an invalid success. Only the named idempotency-constraint conflict triggers transfer replay;
unrelated integrity failures are no longer treated as retries. Existing successful response
fields and accounting operations are unchanged. Registration likewise reports
`EMAIL_ALREADY_REGISTERED` only for an existing email or its specific uniqueness race;
other database integrity failures are not mislabeled as duplicate emails.
If security Problem Details serialization fails, a fixed serializer-independent Problem
Details body uses code `ERROR_RESPONSE_UNAVAILABLE` while preserving the original status.
Other errors outside Spring MVC may still use the container's error response.

The generated OpenAPI document describes the request and response DTOs and highlights
ADMIN operations, but does not enumerate every domain error or authorization rule; this
README is the authoritative detailed API contract.
The examples below omit the common bearer header on authenticated requests. Page examples
show `content`, `totalElements`, `size`, and `number`; Spring's page response also includes
pagination and sorting metadata.

### Authentication

`POST /api/v1/auth/register`:

```json
{"email":"customer@example.test","password":"<strong-password>"}
```

Email is required, email-formatted and at most 320 characters. The password is required,
12–72 characters and at most 72 UTF-8 bytes. `201`:

```json
{"accessToken":"<jwt>","tokenType":"Bearer","expiresIn":900,
 "userId":"11111111-1111-1111-1111-111111111111","email":"customer@example.test"}
```

`POST /api/v1/auth/login` takes the same field names (both required; email-formatted
email). `200` has the same response shape, for example:

```json
{"accessToken":"<jwt>","tokenType":"Bearer","expiresIn":900,
 "userId":"11111111-1111-1111-1111-111111111111","email":"customer@example.test"}
```

`expiresIn` is seconds and depends on server configuration. Tokens appear only in
successful authentication responses.

### Accounts

`POST /api/v1/accounts`, body `{"currency":"inr"}`, returns `201`:

```json
{"id":"22222222-2222-2222-2222-222222222222","accountNumber":"ACC123456789ABC",
 "ownerId":"11111111-1111-1111-1111-111111111111","currency":"INR","balance":0.0000,
 "status":"ACTIVE","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}
```

`GET /api/v1/accounts` returns `200`, for example:

```json
[{"id":"22222222-2222-2222-2222-222222222222","accountNumber":"ACC123456789ABC",
  "ownerId":"11111111-1111-1111-1111-111111111111","currency":"INR","balance":0.0000,
  "status":"ACTIVE","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]
```

`GET /api/v1/accounts/ACC123456789ABC` returns `200`, for example:

```json
{"id":"22222222-2222-2222-2222-222222222222","accountNumber":"ACC123456789ABC",
 "ownerId":"11111111-1111-1111-1111-111111111111","currency":"INR","balance":0.0000,
 "status":"ACTIVE","createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}
```

`GET /api/v1/accounts/ACC123456789ABC/statement?page=0&size=20` returns `200`, for example:

```json
{"content":[],"totalElements":0,"size":20,"number":0}
```

### Transfers

`POST /api/v1/transfers` requires `Idempotency-Key: payment-001` and this body:

```json
{"sourceAccountId":"ACC123456789ABC","destinationAccountId":"ACC123456789DEF",
 "amount":25.0000,"currency":"INR"}
```

Account identifiers are required, at most 64 characters, and may be UUIDs or account
numbers. The source must belong to the caller, including an admin caller. Both accounts
must use the requested currency. `201`:

```json
{"id":"33333333-3333-3333-3333-333333333333","referenceId":"TRF-example",
 "sourceAccountId":"ACC123456789ABC","destinationAccountId":"ACC123456789DEF",
 "amount":25.0000,"currency":"INR","status":"SUCCESS","createdAt":"2026-01-01T00:00:00Z"}
```

`GET /api/v1/transfers?page=0&size=20` returns `200`, for example:

```json
{"content":[{"id":"33333333-3333-3333-3333-333333333333","referenceId":"TRF-example",
 "sourceAccountId":"ACC123456789ABC","destinationAccountId":"ACC123456789DEF",
 "amount":25.0000,"currency":"INR","status":"SUCCESS","createdAt":"2026-01-01T00:00:00Z"}],
 "totalElements":1,"size":20,"number":0}
```

`GET /api/v1/transfers/33333333-3333-3333-3333-333333333333` returns `200`:

```json
{"id":"33333333-3333-3333-3333-333333333333","referenceId":"TRF-example",
 "sourceAccountId":"ACC123456789ABC","destinationAccountId":"ACC123456789DEF",
 "amount":25.0000,"currency":"INR","status":"SUCCESS","createdAt":"2026-01-01T00:00:00Z"}
```

`POST /api/v1/transfers/33333333-3333-3333-3333-333333333333/reverse` returns `201`:

```json
{"id":"44444444-4444-4444-4444-444444444444","referenceId":"TRF-reversal-example",
 "sourceAccountId":"ACC123456789DEF","destinationAccountId":"ACC123456789ABC",
 "amount":25.0000,"currency":"INR","status":"SUCCESS","createdAt":"2026-01-01T00:01:00Z"}
```

### Administration

`POST /api/v1/admin/accounts/22222222-2222-2222-2222-222222222222/opening-balance`
requires `Idempotency-Key: opening-001` and body `{"amount":100.0000}`. `201`:

```json
{"accountId":"22222222-2222-2222-2222-222222222222",
 "journalTransactionId":"55555555-5555-5555-5555-555555555555",
 "amount":100.0000,"currency":"INR","balance":100.0000}
```

`GET /api/v1/admin/reconciliation` returns `200`, for example:

```json
[{"accountId":"22222222-2222-2222-2222-222222222222","accountBalance":100.0000,
  "ledgerBalance":100.0000,"reconciled":true,"currencyConsistent":true,
  "accountingIntegrity":true,"reconciliationIssues":[]}]
```

`GET /api/v1/admin/reconciliation/journals?page=0&size=20` returns `200`, for example:

```json
{"content":[],"totalElements":0,"size":20,"number":0}
```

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
rolls back; it does not partially post. The API returns `500 INTERNAL_ERROR` when it
cannot establish the transaction outcome; the transfer workflow does not automatically
retry. Confirm the outcome before retrying with the same idempotency key.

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
$env:PAYMENT_LEDGER_TEST_DATABASE_URL = "jdbc:postgresql://127.0.0.1:55432/payment_ledger_v6_test"
$env:PAYMENT_LEDGER_TEST_DATABASE_USERNAME = "payment_ledger_test"
$env:PAYMENT_LEDGER_TEST_DATABASE_PASSWORD = "<test-database-password>"
mvn clean test
```

Create a fresh, dedicated disposable `payment_ledger_v6_test` database owned by the test user
for each complete run. Provision and dispose of it outside the test code. Flyway applies
the migrations once to the fresh database; tests retain their uniquely owned fixtures rather than
truncating tables or deleting posted records. The suite verifies the database is empty on
first use and validates the database, current user, session user, and server address and port on each
borrowed connection. The URL must match the one above exactly; aliases and query parameters are rejected.
Independently verify that the listener on port 55432 belongs to the intended disposable PostgreSQL
instance before running the suite; the database identity checks do not verify the listener process.
Run the integration
suite in one test JVM; a separate JVM requires a newly provisioned database. When
`PAYMENT_LEDGER_TEST_DATABASE_URL` is unset, the PostgreSQL tests are explicitly skipped.
The two integration classes execute sequentially under a shared JUnit resource lock even if
JUnit parallel execution is enabled. Do not run another test JVM or process against that
database concurrently. Each suite invocation, including a rerun in the same JVM, requires
a newly provisioned database.
