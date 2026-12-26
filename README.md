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
| `GET` | `/admin/reconciliation` | Admin only |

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

## Database and financial constraints

- V1 creates users/accounts; V2 creates transfers, ledger entries, and idempotency records; V3 creates audit logs and a database trigger that prevents ledger updates/deletes.
- Transfer data and both ledger legs commit or roll back together.
- Both account locks are acquired in ascending UUID order to reduce deadlocks.
- Reversals are new compensating transfers; original ledger entries are preserved. A reversal is rejected if the original recipient no longer has the funds available.
- Registration never accepts a client-supplied role. Provision `ADMIN` users through a controlled database/operator process.
- **Funding is not specified:** account creation starts at zero and there is no deposit/top-up API. A production deployment must define and audit an external funding/settlement integration before customer transfers can spend funds.

## Tests

Run the unit tests and PostgreSQL acceptance suite:

```powershell
mvn clean test
```

The PostgreSQL acceptance suite covers idempotency retries/conflicts, concurrent overspending, rollback, reversals, authorization, and reconciliation. It runs against a separately installed PostgreSQL instance when the following test-only environment variables are set:

```powershell
$env:PAYMENT_LEDGER_TEST_DATABASE_URL = "jdbc:postgresql://localhost:5432/payment_ledger_test"
$env:PAYMENT_LEDGER_TEST_DATABASE_USERNAME = "payment_ledger_test"
$env:PAYMENT_LEDGER_TEST_DATABASE_PASSWORD = "<test-database-password>"
mvn clean test
```

Create `payment_ledger_test` as a dedicated disposable database before running the suite; the tests truncate its tables. When `PAYMENT_LEDGER_TEST_DATABASE_URL` is unset, only unit tests run. The acceptance tests verify PostgreSQL migrations, locking, and transaction behavior against your installed database.
