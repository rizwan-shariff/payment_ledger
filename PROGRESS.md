# Progress

## Phase Order Override
Docker is deferred to Phase 4. Phases 1-3 run without Docker Desktop:
- CI uses GitHub Actions `services: postgres:18`.
- Local tests use PostgreSQL 18 database `ledger_test` via `DB_URL`, `DB_USER`, `DB_PASSWORD`.

## GitHub Issues
| Phase | Issue |
|---|---|
| Phase 1: Bootstrap & CI | #1 |
| Phase 2: Schema & Accounts | #2 |
| Phase 3: Transfer Engine & Concurrency Tests | #3 |
| Phase 4: Dockerization, Load & Crash Testing | #4 |
| Phase 5: Documentation & v1.0.0 Release | #5 |

## Completed Phases

### Phase 1: Bootstrap & CI — PR #6 (Closes #1)
- Maven wrapper (Maven 3.9.9), Spring Boot 4.2.1 parent, Java 25.
- Spring MVC + Actuator health endpoint and `HealthSmokeTest` real HTTP smoke test.
- `.gitattributes` LF rules, `.gitignore`, CI workflow with `services: postgres:18`.
- Commands run:
  - `.\mvnw.cmd -B verify` (JAVA_HOME = JDK 25) -> `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0` (`HealthSmokeTest`), `BUILD SUCCESS`.
- Reviewer verdict: `APPROVED` (no CRITICAL/HIGH/MEDIUM findings). CI `verify` passed; squash-merged as `2901ca8`.

### Phase 2: Schema & Accounts — PR #7 (Closes #2)
- Flyway `V1__schema.sql` (four tables, constraints, FKs, indexes), `V2__triggers.sql` (deferred two-entry/zero-sum constraint triggers, UPDATE/DELETE immutability triggers), `V3__seed_system_account.sql` (SYSTEM id 1, `allow_negative=true`).
- `scripts/verify.sql` covering all five invariants.
- Account endpoints: `POST /accounts`, `GET /accounts/{id}`, `GET /accounts/{id}/entries` (page default 0, size default 20 max 100, `created_at DESC, id DESC`) with `ProblemDetail` errors.
- Tests added: `SchemaAndTriggersTest` (6), `AccountApiTest` (5); real PostgreSQL 18 local `ledger_test`, Flyway clean+migrate per test.
- Commands run and observed results:
  - `.\mvnw.cmd -B verify` (JAVA_HOME=JDK 25, `DB_URL=jdbc:postgresql://localhost:5432/ledger_test`, `DB_USER=ledger`, `DB_PASSWORD=ledger`) -> `Tests run: 12, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.
  - `psql -h localhost -U ledger -d ledger_test -v ON_ERROR_STOP=1 -tA -f scripts/verify.sql` -> exit 0, 0 output lines.
- Reviewer verdict: `APPROVED` (no CRITICAL/HIGH/MEDIUM findings).
