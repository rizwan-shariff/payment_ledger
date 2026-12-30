# Task: Build a crash-safe payment ledger (backend only)

You are a senior backend engineer. Build exactly what is specified here. I am a student and must be able to explain every line in an interview, so choose the simplest correct code over clever code.

## 1. Goal
A service that moves money between accounts such that money is never lost, created, or moved twice, even with concurrent requests, client retries, multiple app instances, and process crashes.

## 2. Tech stack (do not substitute)
- Java 25 (LTS)
- Spring Boot 4.2.x (latest patch, e.g. 4.2.1), Maven with the Maven wrapper (`mvnw`)
- Spring MVC, `spring-boot-starter-actuator`, and `JdbcClient` with hand-written SQL
- PostgreSQL 18 (official Docker image)
- Flyway for migrations
- HikariCP (max pool size 20)
- JUnit 5, AssertJ, Testcontainers with real PostgreSQL
- k6 for load tests, run through its Docker image (pin the version)
- Docker Compose with a multi-stage Dockerfile (use `eclipse-temurin:25-jre-alpine` for runtime so `wget` is available for healthchecks) — introduced in Phase 4
- Spring Boot tests run against local PostgreSQL 18 in Phases 2-3 via env vars `DB_URL`, `DB_USER`, `DB_PASSWORD`; Testcontainers is introduced in Phase 4
- Host machine: Windows 11, 16 GB RAM, Docker Desktop (only required from Phase 4), local PostgreSQL 18 for Phases 2-3. Scripts must run in Windows PowerShell 5.1.

Use Spring Boot 4 starters and APIs (for example `spring-boot-starter-webmvc`, `spring-boot-starter-flyway`, `spring-boot-starter-actuator`). Do not copy Spring Boot 3 configuration. Let the Spring Boot BOM manage dependency versions.

For PostgreSQL 18, mount the Docker volume at `/var/lib/postgresql`, not `/var/lib/postgresql/data`.

## 3. Do NOT
- No frontend, HTML, or dashboard
- No JPA, Hibernate, H2, or Lombok
- No Kafka, Redis, outbox, microservices, Kubernetes, authentication, or AI features
- No `float`, `double`, or decimals for money
- No `synchronized`, `ReentrantLock`, or in-memory maps for correctness. It must stay correct with two app instances.
- No dependencies beyond this list without asking me
- No deleting, skipping, or weakening tests to make them pass
- No invented benchmark numbers, and no claiming something works unless you ran it

## 4. Data model
All money is `BIGINT` in paise. Currency is INR only.

- `accounts`: `id` BIGINT identity, `owner_name` TEXT NOT NULL, `balance` BIGINT NOT NULL DEFAULT 0, `allow_negative` BOOLEAN NOT NULL DEFAULT FALSE, `created_at` TIMESTAMPTZ NOT NULL DEFAULT now(). Constraint: `allow_negative OR balance >= 0`.
- `transfers`: `id` UUID primary key, `idempotency_key` TEXT UNIQUE NOT NULL, `from_account_id` BIGINT NOT NULL, `to_account_id` BIGINT NOT NULL, `amount` BIGINT NOT NULL CHECK (amount > 0), `created_at` TIMESTAMPTZ NOT NULL DEFAULT now(). Constraint: `from_account_id <> to_account_id`.
- `ledger_entries`: `id` BIGINT identity, `transfer_id` UUID NOT NULL, `account_id` BIGINT NOT NULL, `amount` BIGINT NOT NULL CHECK (amount <> 0), `created_at` TIMESTAMPTZ NOT NULL DEFAULT now(). (Signed: debit negative, credit positive.)
- `idempotency_keys`: `key` TEXT primary key, `request_hash` TEXT NOT NULL, `response_status` INT NULL, `response_body` TEXT NULL, `created_at` TIMESTAMPTZ NOT NULL DEFAULT now(). (`response_status` and `response_body` start NULL during in-flight insert and are populated before commit.)

Add foreign keys and indexes required by queries (including `(account_id, created_at DESC, id DESC)` on `ledger_entries` and `(transfer_id)` on `ledger_entries`).

Seed one `SYSTEM` account (id 1, `allow_negative = true`) in a Flyway migration. All deposits are transfers from it, so the whole ledger always sums to zero.

Database-level protection:
- A `DEFERRABLE INITIALLY DEFERRED` constraint trigger on `transfers` and `ledger_entries`: at commit, each transfer has exactly two entries summing to zero.
- Triggers that reject `UPDATE` and `DELETE` on `transfers` and `ledger_entries`.

## 5. API
| Method | Path | Purpose |
|---|---|---|
| POST | `/accounts` | `{ "ownerName": "..." }`, balance starts at 0 |
| GET | `/accounts/{id}` | Account and balance |
| GET | `/accounts/{id}/entries` | Ledger entries, paginated (`page`, `size` default 20 max 100), ordered by `created_at DESC, id DESC` |
| POST | `/transfers` | Header `Idempotency-Key`; body `fromAccountId`, `toAccountId`, `amountPaise` |
| GET | `/transfers/{id}` | Transfer and its two entries |
| GET | `/actuator/health` | Liveness/readiness including DB check |

Errors use `ProblemDetail`:
- 400: missing/blank `Idempotency-Key`, invalid body, same account, non-positive amount, or decimal amount (`10.5` must be rejected, never truncated—disable float-to-int coercion in Jackson)
- 404: unknown account or transfer
- 422: insufficient funds, or a key reused with a different request hash

## 6. Transfer algorithm (follow exactly)
Compute `request_hash` as SHA-256 of the canonical string `fromAccountId + ":" + toAccountId + ":" + amountPaise`.
Run inside one database transaction at `READ COMMITTED`:

1. `INSERT INTO idempotency_keys (key, request_hash) VALUES (?, ?) ON CONFLICT (key) DO NOTHING`.
   - In Postgres `READ COMMITTED`, a concurrent duplicate request blocks here until the first transaction commits or rolls back.
2. If 0 rows were inserted, read the existing row. Different hash: return 422 (do not modify the row). Same hash: return the stored `response_status` and `response_body` with header `Idempotent-Replayed: true`.
3. Lock both accounts with `SELECT ... FOR UPDATE`, one statement each, always lower `id` first to prevent deadlocks.
4. Check both accounts exist (404) and the sender has enough funds (422 unless `allow_negative`). For these business rejections, save the error status and body under the key and commit, with no money moved.
5. Insert the transfer, insert both ledger entries (debit `-amount`, credit `+amount`), update both account balances.
6. Save status `201` and response body under the key and commit.

Request validation (400) happens before the transaction and is not stored. Unexpected errors roll back everything, including the key, so a retry can succeed. Send the HTTP response only after the transaction commits.

## 7. Invariants (must always hold)
1. All ledger entries sum to 0.
2. Each account balance equals the sum of its entries.
3. No normal account (`allow_negative = false`) is negative.
4. One idempotency key creates at most one transfer.
5. Every transfer has exactly two entries.

Write `scripts/verify.sql` that returns only violating rows (with an invariant name column). Empty output means pass.

## 8. Required tests (real PostgreSQL via Testcontainers, real parallel threads)
1. Successful transfer
2. 50 simultaneous requests with one key: exactly 1 transfer, all get the same response (49 replays or identical body)
3. Same key, different body: 422
4. 1,000 concurrent transfers in both directions between two accounts: no deadlocks, correct balances
5. Balance of 100, then 200 concurrent transfers of 10: exactly 10 succeed
6. Forced failure after entries are inserted: nothing persists, and retrying the same key succeeds
7. `UPDATE` and `DELETE` on `transfers` and `ledger_entries` fail at the DB level
8. Decimal (`10.5`), zero (`0`), and negative (`-5`) amounts are rejected with 400
9. `scripts/verify.sql` returns 0 rows after concurrency tests

## 9. Load and crash tests
- `load/transfer.js` (k6): 80% of traffic on 1% of accounts (hot accounts). Report throughput, p50, p95, p99, and error rate.
- `scripts/crash-test.ps1`: start load against the running app, run `docker compose kill app` midway, restart it. The client retries each unanswered request with the SAME `Idempotency-Key` until it gets a response. Then run `verify.sql` and compare unique successful keys with the transfer count.
- `scripts/demo.ps1`: a 3-minute walkthrough (create accounts, deposit from SYSTEM account, transfer, replay the same key, show entries, run `verify.sql`).

## 10. Project setup & Docker
- Dockerization is introduced in Phase 4 (deferred from Phase 1 because Docker Desktop is not required during Phases 1-3).
- `docker compose up --build` must start Postgres 18 and the app with healthchecks. Cap Postgres at `1g` and app at `512m` (with `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75.0`).
- Include a second app service (`app2`, optional profile `ha` or exposed on a second port) so multi-instance safety can be demonstrated.
- Add `.gitattributes` forcing LF endings for `mvnw`, `*.sh`, and `*.sql`.
- Add `.github/workflows/ci.yml` running `./mvnw verify` on pull requests and pushes to `main`, with a GitHub Actions `services: postgres:18` container for tests.
- Keep a clear structure: `controller`, `service`, `repository`, `model`. No needless interfaces or layers.

## 11. Build phases (execute in order)
- **Phase 1 (Bootstrap & CI):** Maven wrapper, Spring Boot 4.2.x `pom.xml`, `.gitattributes`, `/actuator/health` smoke test, and `.github/workflows/ci.yml` using a GitHub Actions `services: postgres:18` container. No Docker required locally.
- **Phase 2 (Schema & Accounts):** Flyway migrations (tables, constraints, SYSTEM account seed, immutability + balance triggers), `scripts/verify.sql`, Account endpoints, and integration tests against local PostgreSQL 18 (`ledger_test` database, configured via env vars `DB_URL`, `DB_USER`, `DB_PASSWORD`). No Docker required locally.
- **Phase 3 (Transfer Engine & Concurrency Tests):** Transfer algorithm (Section 6), strict Jackson integer validation, `ProblemDetail` exception handler, `GET /transfers/{id}`, all 9 required integration/concurrency tests (Section 8) against local PostgreSQL 18, and `scripts/demo.ps1` running against `.\mvnw.cmd spring-boot:run`. No Docker required locally.
- **Phase 4 (Dockerization, Load & Crash Testing):** Multi-stage `Dockerfile`, `docker-compose.yml` (Postgres 18 with `/var/lib/postgresql` volume + `app` + optional `app2`), Testcontainers profile/switch, `load/transfer.js` (k6), `scripts/crash-test.ps1`. Actually run them and verify `verify.sql` returns empty. Pause before Phase 4 if Docker Desktop is not running and ask the user to start it.
- **Phase 5 (README & v1.0.0 Release):** Write `README.md` with architecture notes, locking/idempotency explanation, how to run, and **only real measured numbers** from Phase 4 runs. Tag `v1.0.0` and publish the GitHub Release.

## 12. Git, GitHub & Workflow Rules
- Remote repository: `https://github.com/rizwan-shariff/payment_ledger`
- Never commit directly to `main` after initial repo setup.
- For every phase:
  1. Sync `main` (`git checkout main && git pull origin main`) and create a branch (`feat/phase-1-bootstrap`, `feat/phase-2-schema-accounts`, etc.).
  2. Implement the phase with clean, atomic conventional commits (`feat:`, `test:`, `fix:`, `chore:`, `docs:`).
  3. Run `./mvnw verify` and confirm all tests pass.
  4. Call `@reviewer` on the diff against `main`. Fix all real bugs and re-run `./mvnw verify`.
  5. Update `PROGRESS.md` with what was built, commands run, and observed results.
  6. Push the branch (`git push -u origin <branch>`).
  7. Open a GitHub Pull Request using `gh pr create --title "<Phase title>" --body "<Summary, test results, reviewer findings>"`.
  8. Merge the PR using `gh pr merge --squash --delete-branch` once local tests pass and `@reviewer` approves, then pull `main` before starting the next phase.
- Do all phases in order; the only allowed pause is before Phase 4 when Docker Desktop is not running.
- On a new session, read `PROGRESS.md` and `git status` and continue from the next incomplete phase.
- Same error twice: stop and report it with the exact error log.
- Never weaken tests.