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

### Phase 3: Transfer Engine & Concurrency Tests — PR #8 (Closes #3)
- `TransferService` follows SPEC Section 6 exactly: SHA-256 canonical hash, `INSERT ... ON CONFLICT DO NOTHING` claim, replay with `Idempotent-Replayed: true`, ascending-id `SELECT ... FOR UPDATE`, stored 404/422 rejections committed with no money moved, 201 response stored before commit, HTTP response sent only after commit; unexpected errors roll back everything.
- `POST /transfers` and `GET /transfers/{id}`; strict Jackson `accept-float-as-int: false` rejects `10.5` with 400; `ProblemDetail` for 400/404/405/415/422/500.
- `scripts/demo.ps1` (PowerShell 5.1) runs against `.\mvnw.cmd spring-boot:run`: creates accounts, deposits from SYSTEM, transfers, replays same key, shows 422 for same key + different body, prints entries, runs `verify.sql`, stops app.
- Tests added: `TransferApiTest` (6), `TransferConcurrencyTest` (4), `TransferRollbackTest` (1, Mockito spy on real `IdempotencyRepository` forcing failure after entries/balances are written). All 9 SPEC Section 8 tests covered; concurrency tests use real virtual threads + latch against real HTTP server and PostgreSQL.
- Reviewer round 1 found HIGH boxed-`Long` `==` same-account bug for ids > 127; fixed in `e120e09` with value comparison + regression test; medium demo error-body display and low handler/logging findings also fixed. Round 2 verdict: `APPROVED`.
- Commands run and observed results:
  - `.\mvnw.cmd -B verify` (JAVA_HOME=JDK 25, local PostgreSQL 18 `ledger_test`) -> `Tests run: 23, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.
  - `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\demo.ps1 -StepDelaySeconds 0` -> exit 0; `HTTP 201, Idempotent-Replayed: true`, "Response body identical to original: True", `HTTP 422` with ProblemDetail `"Idempotency-Key was already used with a different request"`, `PASS: verify.sql returned 0 rows - no invariant violations.`

### Phase 4: Dockerization, Load & Crash Testing — PR #9 (Closes #4)
- Multi-stage `Dockerfile` (`maven:3.9-eclipse-temurin-25-alpine` build -> `eclipse-temurin:25-jre-alpine` runtime, non-root `ledger` user, `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75.0`, `wget` healthcheck), `.dockerignore`, `docker-compose.yml`:
  - `postgres`: `postgres:18`, volume mounted at `/var/lib/postgresql`, `mem_limit: 1g`, `pg_isready` healthcheck, host port `5433:5432` (avoid clashing with local PostgreSQL on 5432).
  - `app`: build from Dockerfile, port `8080:8080`, `mem_limit: 512m`, `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75.0`, waits for postgres healthy, wget healthcheck.
  - `app2`: optional profile `ha`, port `8081:8080`, `mem_limit: 512m`, same env/healthcheck.
- Testcontainers switch: `pom.xml` adds `testcontainers-junit-jupiter` and `testcontainers-postgresql` (versions from Spring Boot BOM 2.0.5) plus Maven profile `testcontainers` (`-Ptestcontainers`) that sets `testcontainers=true` and `user.timezone=UTC` for the test JVM. `AbstractIntegrationTest` starts one shared `postgres:18` container when that flag is set and overrides the datasource via `@DynamicPropertySource`. Default runs (local PG / CI `services: postgres:18`) are unchanged. UTC is needed because the `postgres:18` image rejects the host JVM's legacy `Asia/Calcutta` zone name at connection startup.
- `load/transfer.js`: k6 script, pinned `grafana/k6:0.57.0`; default 50 VUs for 60s, 200 accounts, hot set = 1% (2 accounts) receives 80% of traffic, 20% spread over the other 198 accounts; unique `Idempotency-Key` per iteration.
- `scripts/crash-test.ps1` (PowerShell 5.1): starts Compose stack, funds accounts, runs 4 background HTTP workers retrying unanswered requests with the SAME key (bounded per-request deadline, 5s request timeout), runs `docker compose kill app` mid-load, restarts with `docker compose up -d app`, waits for health, then compares client successful keys with DB transfers and runs `verify.sql` via psql inside the postgres container.
- Commands run and observed results:
  - `docker compose up -d --build` -> `ledger-postgres-1` healthy, `ledger-app-1` started; `curl.exe -s http://localhost:8080/actuator/health` -> `{"groups":["liveness","readiness"],"status":"UP"}`; `docker stats --no-stream` -> app 166.9MiB / 512MiB, postgres 72.95MiB / 1GiB.
  - `docker run --rm -v "C:\Users\Rehan Shariff  S M\Desktop\ledger\load:/scripts" -e BASE_URL=http://host.docker.internal:8080 -e VUS=50 -e DURATION=60s -e ACCOUNTS=200 grafana/k6:0.57.0 run /scripts/transfer.js` ->
    - `checks`: 100.00% (16530 out of 16530 "transfer accepted (201)")
    - `http_req_failed`: 0.00% (0 out of 16930)
    - `http_reqs`: 16930, 265.34/s (includes 400 setup requests: 200 account creations + 200 deposits)
    - `iterations`: 16530, 259.07/s
    - `http_req_duration`: avg 177.33ms, p(50) 158.42ms, p(95) 330.2ms, p(99) 423.84ms, max 690.65ms
  - `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\crash-test.ps1` (defaults: 4 workers, 20s load, kill after 8s; run id 20261231140031909) ->
    - Client logical requests: 2390; retries (same key): 74; unique successful keys: 2390
    - DB transfers for run: 2390; DB stored 201 keys for run: 2390
    - `verify.sql` returned 0 rows; PASS line: `2390 unique successful keys == 2390 stored transfers; verify.sql returned 0 rows; 74 retries used the same Idempotency-Key.`
  - Multi-instance check with `docker compose --profile ha up -d app2` (app on 8080, app2 on 8081, temporary script in `target/` not committed):
    - Same key sent to instance 1 then instance 2 -> `HTTP 201 replayed=False` then `HTTP 201 replayed=True identicalBody=True`; same key + different body on instance 2 -> `HTTP 422`.
    - 100 concurrent bidirectional transfers alternating between 8080 and 8081 -> 0 failures; final balances alice=900, bob=1100 as expected; `verify.sql` output 0 lines.
  - `.\mvnw.cmd -B verify` (local PostgreSQL 18 `ledger_test`) -> `Tests run: 23, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.
  - `.\mvnw.cmd -B verify -Ptestcontainers` (Testcontainers `postgres:18`) -> `Tests run: 23, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.
- Reviewer verdict: `APPROVED` (no CRITICAL/HIGH findings; 5 LOW observations accepted without code change: probabilistic 80/20 traffic split and `ACCOUNTS=1` edge, health/stats figures not captured to file, timezone/flag only in the Maven profile, crash-test leaves stack running, shared Testcontainer reaped by Ryuk).
- CI `verify` passed; squash-merged as `40b864b`.

### Phase 5: README & v1.0.0 Release — PR #10 (Closes #5)
- `README.md`: architecture, data model, detailed locking/deadlock-avoidance and idempotency explanation, transaction boundaries, database-level protections, integer-only money, API table with PowerShell examples, how to run (Docker Compose + local PostgreSQL), tests, demo, configuration, repository layout, limitations.
- Only real measured numbers from the Phase 4 runs are quoted: k6 (16,530 transfer iterations at 259.07/s, 16,930 HTTP requests at 265.34/s including setup, 100% checks, 0.00% error rate, avg 177.33 ms / p50 158.42 ms / p95 330.20 ms / p99 423.84 ms), crash test (2,390 unique keys == 2,390 transfers, 74 same-key retries, `verify.sql` 0 rows), and the two-instance check (cross-instance replay/422, 100 bidirectional transfers 0 failures, balances 900/1100).
- Reviewer verdict: `APPROVED` (no CRITICAL/HIGH/MEDIUM findings). Three LOW wording-precision suggestions applied to README: retry count described as retry attempts during the kill/restart window; multi-instance `GET /transfers/{id}` described as HTTP 200 check (body asserted in `TransferApiTest`); `verify.sql` checks described as run after the crash test and separately after the multi-instance check, with no claim of a separate post-k6 invocation.
- PR #10 squash-merged to `main`; annotated tag `v1.0.0` and GitHub Release `v1.0.0` published from the merged commit.
