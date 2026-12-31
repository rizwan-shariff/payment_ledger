# Payment Ledger

A crash-safe, idempotent payment ledger backend built with **Java 25**, **Spring Boot 4.2.1**, **Spring MVC**, **JdbcClient** (hand-written SQL), **Flyway**, and **PostgreSQL 18**. Money is stored as integer paise (`BIGINT` / Java `long`) — no floating point or decimals are ever used for money.

The service moves money between accounts so that money is never lost, created, or moved twice, even with concurrent requests, client retries, multiple application instances, and process crashes mid-request.

---

## Table of contents

- [Guarantees](#guarantees)
- [Architecture](#architecture)
- [How correctness works](#how-correctness-works)
  - [Idempotency](#idempotency)
  - [Locking and deadlock avoidance](#locking-and-deadlock-avoidance)
  - [Transaction boundaries](#transaction-boundaries)
  - [Database-level protections](#database-level-protections)
  - [Integer-only money](#integer-only-money)
- [API](#api)
- [How to run](#how-to-run)
- [Tests](#tests)
- [Demo walkthrough](#demo-walkthrough)
- [Load test (k6) — measured results](#load-test-k6--measured-results)
- [Crash test — measured results](#crash-test--measured-results)
- [Multi-instance check — measured results](#multi-instance-check--measured-results)
- [Configuration](#configuration)
- [Repository layout](#repository-layout)

---

## Guarantees

`scripts/verify.sql` checks these five invariants and returns only violating rows (empty output = pass):

1. All ledger entries sum to 0.
2. Each account balance equals the sum of its entries.
3. No normal account (`allow_negative = false`) has a negative balance.
4. One idempotency key creates at most one transfer.
5. Every transfer has exactly two ledger entries.

These hold after every test and after the crash test. `scripts/verify.sql` also returned zero rows when run directly against the Compose database after the load and multi-instance runs (the crash test ran later against that same database, so its check covered the data those runs had created as well).

---

## Architecture

```
HTTP request
   │
   ▼
Controller  (Spring MVC, validation, ProblemDetail mapping)
   │
   ▼
Service     (@Transactional, transfer algorithm, idempotency replay)
   │
   ▼
Repository  (JdbcClient, hand-written SQL, row mapping)
   │
   ▼
PostgreSQL 18  (constraints, unique indexes, row locks, triggers, Flyway schema)
```

- **Controllers** only handle HTTP concerns. `TransferController` rejects invalid requests (400) *before* opening a transaction.
- **Services** own the transaction boundaries and the business rules. `TransferService` implements the transfer algorithm in a single `READ COMMITTED` transaction; the HTTP response is written only after that transaction commits.
- **Repositories** are thin classes with explicit SQL. There is no JPA, Hibernate, H2, Lombok, or in-memory state used for correctness.
- **PostgreSQL** is the source of truth for uniqueness, locking, and invariants. The schema is created by Flyway migrations in `src/main/resources/db/migration`:
  - `V1__schema.sql` — tables, constraints, foreign keys, indexes.
  - `V2__triggers.sql` — deferred two-entry/zero-sum constraint triggers and `UPDATE`/`DELETE` immutability triggers on `transfers` and `ledger_entries`.
  - `V3__seed_system_account.sql` — the `SYSTEM` account (id `1`, `allow_negative = true`). All deposits are transfers from it, so the whole ledger always sums to zero.

### Data model

| Table | Purpose |
|---|---|
| `accounts` | `id` identity, `owner_name`, `balance` (paise, `BIGINT`), `allow_negative`, `created_at`. Check: `allow_negative OR balance >= 0`. |
| `transfers` | `id` UUID, unique `idempotency_key`, `from_account_id`, `to_account_id`, `amount > 0`, `created_at`. Check: `from_account_id <> to_account_id`. |
| `ledger_entries` | `id` identity, `transfer_id`, `account_id`, signed `amount <> 0` (debit negative, credit positive), `created_at`. Indexed by `(account_id, created_at DESC, id DESC)` and `(transfer_id)`. |
| `idempotency_keys` | `key` primary key, `request_hash`, nullable `response_status` / `response_body` (populated before commit), `created_at`. |

---

## How correctness works

### Idempotency

For `POST /transfers` the client sends an `Idempotency-Key` header. The request hash is `SHA-256(fromAccountId + ":" + toAccountId + ":" + amountPaise)`.

Inside the transaction:

1. **Claim the key:** `INSERT INTO idempotency_keys (key, request_hash) VALUES (?, ?) ON CONFLICT (key) DO NOTHING`.
   In PostgreSQL `READ COMMITTED`, a concurrent request with the same key blocks on the unique index until the first transaction commits or rolls back.
2. **If 0 rows were inserted:**
   - Different request hash → return **422** without modifying the stored row.
   - Same request hash → return the stored status and body with header **`Idempotent-Replayed: true`**.
3. **If the key was claimed:** lock accounts, validate funds, write the transfer, entries and balances, then store the `201` status and response body under the key before commit.
4. **Business rejections** (unknown account → 404, insufficient funds → 422) are also stored under the key and committed, with no money moved and no transfer created. Replaying the same request returns the stored rejection with `Idempotent-Replayed: true`.
5. **Request validation errors** (missing/blank key, invalid body, same account, non-positive or decimal amount → 400) happen before the transaction and are never stored.
6. **Unexpected errors** roll back everything — including the idempotency key, transfer, entries and balance updates — so the client can retry the same key and succeed.

Because the key lives in PostgreSQL, replay protection works across multiple application instances and across restarts.

### Locking and deadlock avoidance

After claiming the key, the service locks both accounts with `SELECT ... FOR UPDATE`, one statement per account, **always in ascending account id order**:

```sql
SELECT id, owner_name, balance, allow_negative, created_at
  FROM accounts
 WHERE id = :id
   FOR UPDATE
```

- Two opposite-direction transfers (A → B and B → A) acquire locks in the same order, so they cannot deadlock each other.
- While the row lock is held, the sender's balance cannot change under the transaction, so the insufficient-funds check and the balance update are atomic.
- If the sender has `allow_negative = true` (the `SYSTEM` account), the funds check is skipped.
- No `synchronized`, `ReentrantLock`, or in-memory map is used anywhere; all coordination is done by PostgreSQL row locks and the unique index on `idempotency_keys.key`. This is why a second app instance (`app2` in Compose) is safe.

### Transaction boundaries

- `TransferService.transfer(...)` is `@Transactional` and returns a `TransferResult` only after Spring's transactional proxy commits. The controller writes the HTTP response afterwards, so a client can never receive `201` for a transaction that later rolls back.
- One transaction contains: idempotency claim, account locks, business checks, transfer insert, two ledger-entry inserts, two balance updates, and saving the stored response.
- HikariCP pool size is capped at **20** (`spring.datasource.hikari.maximum-pool-size: 20`).

### Database-level protections

Even code paths that bypass the service cannot break the ledger:

- A `DEFERRABLE INITIALLY DEFERRED` constraint trigger on `transfers` and `ledger_entries` verifies at commit that every transfer has exactly two entries summing to zero.
- Triggers reject `UPDATE` and `DELETE` on `transfers` and `ledger_entries` (append-only history).
- A check constraint prevents negative balances on normal accounts.
- `idempotency_keys.key` is a primary key, `transfers.idempotency_key` is unique, and `transfers` requires `amount > 0` and distinct accounts.

### Integer-only money

- All amounts are `long` in Java and `BIGINT` in PostgreSQL, in paise.
- Jackson is configured with `spring.jackson.deserialization.accept-float-as-int: false`, so a decimal such as `10.5` for `amountPaise` is rejected with **400** instead of being silently truncated to `10`. Zero and negative amounts are also rejected with 400.

---

## API

All error responses use `application/problem+json` (`ProblemDetail`: `status`, `title`, `detail`).

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/accounts` | Create an account: `{ "ownerName": "..." }`, balance starts at 0. Returns `201`. |
| `GET` | `/accounts/{id}` | Account and current balance. `404` if unknown. |
| `GET` | `/accounts/{id}/entries?page=0&size=20` | Ledger entries ordered by `created_at DESC, id DESC`. `size` defaults to 20, max 100. |
| `POST` | `/transfers` | Header `Idempotency-Key`; body `{ "fromAccountId", "toAccountId", "amountPaise" }`. Returns `201` (or the stored status on replay, with `Idempotent-Replayed: true`). |
| `GET` | `/transfers/{id}` | Transfer and its two entries. `404` if unknown. |
| `GET` | `/actuator/health` | Liveness/readiness, including DB check. |

Error statuses:

- **400** — missing/blank `Idempotency-Key`, invalid JSON/body, same account, missing fields, non-positive amount, decimal amount.
- **404** — unknown account or transfer (unknown account on a transfer is stored and replayed).
- **422** — insufficient funds, or an `Idempotency-Key` reused with a different request (the stored row is left untouched).
- **405 / 415** — unsupported method / content type, also returned as `ProblemDetail`.

### Example (PowerShell)

```powershell
$base = "http://localhost:8080"

# Create two accounts
$alice = Invoke-RestMethod -Method Post -Uri "$base/accounts" -ContentType "application/json" -Body '{"ownerName":"Alice"}'
$bob   = Invoke-RestMethod -Method Post -Uri "$base/accounts" -ContentType "application/json" -Body '{"ownerName":"Bob"}'

# Deposit 1000 paise from SYSTEM (account 1) to Alice
Invoke-RestMethod -Method Post -Uri "$base/transfers" -ContentType "application/json" `
  -Headers @{ "Idempotency-Key" = "deposit-1" } `
  -Body (@{ fromAccountId = 1; toAccountId = $alice.id; amountPaise = 1000 } | ConvertTo-Json)

# Transfer 250 paise from Alice to Bob
$body = @{ fromAccountId = $alice.id; toAccountId = $bob.id; amountPaise = 250 } | ConvertTo-Json
$first = Invoke-WebRequest -Method Post -Uri "$base/transfers" -ContentType "application/json" `
  -Headers @{ "Idempotency-Key" = "transfer-1" } -Body $body -UseBasicParsing
$first.Content

# Replay the same key and body -> same body, header Idempotent-Replayed: true
$replay = Invoke-WebRequest -Method Post -Uri "$base/transfers" -ContentType "application/json" `
  -Headers @{ "Idempotency-Key" = "transfer-1" } -Body $body -UseBasicParsing
$replay.Headers["Idempotent-Replayed"]
```

---

## How to run

### Prerequisites

- **JDK 25** (set `JAVA_HOME` to it if it is not your default).
- **Docker Desktop** for the Compose stack, Testcontainers, and the k6 Docker image. Docker is only needed from Phase 4 onward.
- Alternatively, a local **PostgreSQL 18** for running the app or tests without Docker.

### Option 1: Docker Compose

```powershell
docker compose up --build
```

This starts:

| Service | Image / build | Port | Memory cap | Notes |
|---|---|---|---|---|
| `postgres` | `postgres:18` | `5433:5432` on host | `1g` | Volume mounted at `/var/lib/postgresql`; `pg_isready` healthcheck; DB/user/password `ledger`. Host port 5433 avoids clashing with a local PostgreSQL on 5432. |
| `app` | built from `Dockerfile` | `8080:8080` | `512m` | Waits for Postgres to be healthy; `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75.0`; healthcheck via `wget /actuator/health`. |
| `app2` | optional, profile `ha` | `8081:8080` | `512m` | Second instance sharing the same PostgreSQL, for multi-instance checks. |

```powershell
# Health
curl.exe -s http://localhost:8080/actuator/health
# {"groups":["liveness","readiness"],"status":"UP"}

# Start the optional second instance
docker compose --profile ha up -d app2
curl.exe -s http://localhost:8081/actuator/health
```

The `Dockerfile` is multi-stage: `maven:3.9-eclipse-temurin-25-alpine` builds the jar (`target/payment-ledger.jar`), and `eclipse-temurin:25-jre-alpine` runs it as a non-root `ledger` user with a `wget` healthcheck.

### Option 2: Local Maven + PostgreSQL

Create a database and user (for example `ledger_test` owned by `ledger` / password `ledger`), then:

```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-25.0.4.7-hotspot"   # JDK 25
$env:DB_URL    = "jdbc:postgresql://localhost:5432/ledger_test"
$env:DB_USER   = "ledger"
$env:DB_PASSWORD = "ledger"

.\mvnw.cmd spring-boot:run
```

Flyway creates the schema and seeds the `SYSTEM` account automatically at startup. Defaults when the env vars are unset are `jdbc:postgresql://localhost:5432/ledger_test`, user `ledger`, password `ledger`.

---

## Tests

Integration tests exercise the real HTTP API against a real PostgreSQL 18 database. Each test starts from a fresh schema (`Flyway clean` + `migrate`) and the concurrency tests send real parallel HTTP requests from virtual threads.

```powershell
# Local PostgreSQL 18 via environment variables (as above)
.\mvnw.cmd -B verify

# Real postgres:18 Testcontainer via the testcontainers Maven profile
.\mvnw.cmd -B verify -Ptestcontainers
```

Both commands were run for this release and reported:

```
Tests run: 23, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

GitHub Actions (`.github/workflows/ci.yml`) runs `./mvnw verify` on pull requests and pushes to `main` with a `services: postgres:18` container.

| Test class | Tests | Covers |
|---|---|---|
| `HealthSmokeTest` | 1 | `/actuator/health` returns 200. |
| `SchemaAndTriggersTest` | 6 | SYSTEM seed, balance constraint, deferred two-entry/zero-sum trigger, `UPDATE`/`DELETE` rejected on `transfers` and `ledger_entries`, `verify.sql` clean. |
| `AccountApiTest` | 5 | Create/fetch account, validation 400s, 404, entry pagination/ordering. |
| `TransferApiTest` | 6 | Successful transfer + `GET /transfers/{id}`; replay with header; stored 404 and 422 rejections replay; invalid bodies/keys rejected with 400 and not stored; same-account guard for ids above `Long` cache. |
| `TransferConcurrencyTest` | 4 | 50 simultaneous same-key requests (1 transfer, 49 replays, identical body); 1,000 concurrent bidirectional transfers without deadlocks; balance 100 with 200 concurrent transfers of 10 (exactly 10 succeed); `verify.sql` returns 0 rows after concurrency. |
| `TransferRollbackTest` | 1 | Forced failure after transfer/entries/balances are written (Mockito spy on the real `IdempotencyRepository`) rolls back everything; retry with the same key succeeds. |

The Testcontainers switch is in `AbstractIntegrationTest`: when `-Ptestcontainers` sets `testcontainers=true`, one shared `postgres:18` container is started and the datasource is pointed at it via `@DynamicPropertySource`. The profile also sets `user.timezone=UTC` for the test JVM because the `postgres:18` image rejects the host JVM's legacy `Asia/Calcutta` zone name at connection startup. The default local-PostgreSQL and CI paths are unchanged.

---

## Demo walkthrough

`scripts/demo.ps1` is a narrated walkthrough for Windows PowerShell 5.1. By default it starts the app itself with `.\mvnw.cmd spring-boot:run`, waits for `/actuator/health`, and stops the process tree when finished. It creates two accounts, deposits from `SYSTEM`, transfers money, replays the same key (showing `Idempotent-Replayed: true` and an identical body), reuses the key with a different body (422 `ProblemDetail`), prints balances and entries, runs `scripts/verify.sql`, and checks for zero violations.

```powershell
.\scripts\demo.ps1                      # ~3 minute paced walkthrough
.\scripts\demo.ps1 -StepDelaySeconds 0  # no pauses
.\scripts\demo.ps1 -NoStart             # app already running on port 8080
```

The demo needs `psql` on `PATH` or at `C:\Program Files\PostgreSQL\18\bin\psql.exe`; it reads the database connection from `DB_URL`, `DB_USER`, `DB_PASSWORD` (defaulting to the local `ledger_test` settings).

---

## Load test (k6) — measured results

`load/transfer.js` runs under the pinned Docker image `grafana/k6:0.57.0`. For the default configuration it creates **200 accounts**, each funded by a transfer from `SYSTEM`, then for **60 seconds** with **50 VUs**:

- **80%** of requests move money between the **hottest 1% of accounts** (2 accounts), maximising row-lock contention.
- **20%** use pairs drawn from the other 198 accounts.
- Every request has a unique `Idempotency-Key`, so the run measures the full transfer path rather than replays.

```powershell
docker compose up -d --build

docker run --rm -v "${PWD}\load:/scripts" `
  -e BASE_URL=http://host.docker.internal:8080 `
  -e VUS=50 -e DURATION=60s -e ACCOUNTS=200 `
  grafana/k6:0.57.0 run /scripts/transfer.js
```

Measured on **2026-12-31** on the development machine (Windows 11, 16 GB RAM, Docker Desktop, Compose stack above — `app` limited to 512 MB, `postgres` to 1 GB), with the default 50 VUs / 60 s / 200 accounts:

| Metric | Measured value |
|---|---|
| Transfer iterations (`iterations`) | **16,530** — **259.07 iterations/s** |
| HTTP requests (`http_reqs`, includes 400 setup requests: 200 accounts + 200 deposits) | **16,930** — **265.34 requests/s** |
| Checks — `transfer accepted (201)` | **100.00%** (16,530 / 16,530) |
| Error rate (`http_req_failed`) | **0.00%** (0 / 16,930) |
| Latency — average | **177.33 ms** |
| Latency — p50 | **158.42 ms** |
| Latency — p95 | **330.20 ms** |
| Latency — p99 | **423.84 ms** |
| Latency — max | **690.65 ms** |

These are single-run figures from one machine, not a benchmark or a capacity guarantee; throughput and latency depend on hardware, Docker resources, and how contended the hot accounts are.

---

## Crash test — measured results

`scripts/crash-test.ps1` (Windows PowerShell 5.1) verifies that killing the application mid-request never loses or duplicates money:

1. Starts the Compose stack and waits for health.
2. Creates and funds four accounts.
3. Starts 4 background HTTP workers that send transfers continuously for 20 seconds.
4. After 8 seconds runs `docker compose kill app` (hard kill of the Java process), waits 2 seconds, then `docker compose up -d app` and waits for health again.
5. Every unanswered request (connection error, timeout, connection reset, or 5xx) is retried with the **same `Idempotency-Key`** and body until it gets a definitive answer.
6. Compares the client's unique successful (`201`) keys with the number of `transfers` rows and stored `201` idempotency keys for the run, then runs `scripts/verify.sql` against the Postgres container.

```powershell
.\scripts\crash-test.ps1
# Optional parameters: -LoadSeconds 20 -KillAfterSeconds 8 -Workers 4 -InitialAccounts 4
```

Measured run (run id `20261231140031909`, 4 workers, 20 s load, kill at 8 s):

```
=== Killing app container mid-load: docker compose kill app ===
 Container ledger-app-1 Killed
=== Restarting app container: docker compose up -d app ===
 Container ledger-app-1 Started
App is healthy again; workers are retrying unanswered requests with the same keys.

=== Results ===
Client logical requests:      2390
Client retries (same key):    74
Client successful keys:       2390
Client unique successful keys:2390
DB transfers for this run:    2390
DB stored 201 keys for run:   2390

=== Running scripts/verify.sql inside postgres container ===
verify.sql returned 0 rows.

PASS: 2390 unique successful keys == 2390 stored transfers; verify.sql returned 0 rows; 74 retries used the same Idempotency-Key.
```

The client made 74 retry attempts for unanswered requests during the kill/restart window (a request that was still unanswered after the restart could be retried more than once, so this counts attempts, not distinct keys). For each unanswered request, either the transaction had not committed — PostgreSQL rolled it back, so the retry created the transfer — or it had already committed, so the retry was replayed from `idempotency_keys`. In both cases exactly one transfer exists per successful key, and the invariant script reports zero violations.

---

## Multi-instance check — measured results

The Compose file includes an optional second application instance so multi-instance safety can be demonstrated against the same PostgreSQL database:

```powershell
docker compose --profile ha up -d app2   # app on :8080, app2 on :8081
```

On **2026-12-31** the following was executed against `app` (8080) and `app2` (8081) sharing the Compose `postgres`:

- Same `Idempotency-Key` and body sent first to 8080, then to 8081:
  - 8080 → `HTTP 201`, `Idempotent-Replayed` absent.
  - 8081 → `HTTP 201`, `Idempotent-Replayed: true`, **identical response body**.
- Same key with a different amount sent to 8081 → `HTTP 422` (`ProblemDetail`).
- `GET /transfers/{id}` on the other instance returned `HTTP 200` (the full transfer-with-two-entries body is asserted by `TransferApiTest`).
- **100 concurrent bidirectional transfers** (20 PowerShell background workers × 5 requests, alternating direction and alternating between 8080 and 8081) → **0 failures**; final balances Alice `900` and Bob `1100` matched expectations.
- `verify.sql` was run separately against the Compose database after this check and returned **0 rows**.

---

## Configuration

| Setting | Default | Notes |
|---|---|---|
| `DB_URL` | `jdbc:postgresql://localhost:5432/ledger_test` | JDBC URL. Compose sets `jdbc:postgresql://postgres:5432/ledger`. |
| `DB_USER` | `ledger` | Database user. |
| `DB_PASSWORD` | `ledger` | Database password. |
| `spring.datasource.hikari.maximum-pool-size` | `20` | Per application instance. |
| `JAVA_TOOL_OPTIONS` | `-XX:MaxRAMPercentage=75.0` in Docker | Keeps the JVM heap within the 512 MB container limit. |
| `spring.jackson.deserialization.accept-float-as-int` | `false` | Rejects decimal JSON numbers for integer fields. |
| `management.endpoints.web.exposure.include` | `health` | Only `/actuator/health` is exposed. |

Compose resource caps (`mem_limit`): `postgres` 1 GB, `app` 512 MB, `app2` 512 MB.

---

## Repository layout

```
.
├── Dockerfile                  # multi-stage build -> eclipse-temurin:25-jre-alpine
├── docker-compose.yml          # postgres:18 + app + optional app2 (profile "ha")
├── pom.xml                     # Spring Boot 4.2.1, Java 25, Testcontainers profile
├── load/
│   └── transfer.js             # k6 load test (80% traffic on hottest 1% accounts)
├── scripts/
│   ├── verify.sql              # returns only invariant-violating rows (empty = pass)
│   ├── demo.ps1                # narrated 3-minute walkthrough (PowerShell 5.1)
│   └── crash-test.ps1          # kill app mid-load, retry same keys, verify invariants
├── src/main/java/com/example/ledger/
│   ├── controller/             # AccountController, TransferController, ApiExceptionHandler
│   ├── service/                # AccountService, TransferService (@Transactional algorithm)
│   ├── repository/             # AccountRepository, TransferRepository, IdempotencyRepository
│   └── model/                  # records + ApiException
├── src/main/resources/
│   ├── application.yml
│   └── db/migration/           # V1 schema, V2 triggers, V3 SYSTEM account seed
├── src/test/java/com/example/ledger/
│   ├── AbstractIntegrationTest.java   # real HTTP + PostgreSQL, Flyway clean/migrate per test
│   ├── HealthSmokeTest.java
│   ├── SchemaAndTriggersTest.java
│   ├── AccountApiTest.java
│   ├── TransferApiTest.java
│   ├── TransferConcurrencyTest.java
│   └── TransferRollbackTest.java
├── .github/workflows/ci.yml    # ./mvnw verify with services: postgres:18
└── PROGRESS.md                 # phase-by-phase commands and observed results
```

---

## Limitations

- Single currency (INR), stored as integer paise.
- No authentication/authorization — intended as a backend ledger exercise.
- Transfers and ledger entries are append-only; there is no reversal or cancellation endpoint. A reversal would be a new transfer in the opposite direction.
- Load figures above are from one local run, not a production benchmark.
