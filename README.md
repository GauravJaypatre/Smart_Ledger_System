# Payments & Ledger Service

A backend service that moves money safely: double-entry ledger, concurrency-safe transfers, idempotent
requests, Redis rate limiting and caching, async statements, and a reconciliation job that proves the books balance.

**Stack:** Java 17, Spring Boot 3.4, Spring Data JPA/Hibernate, Spring Security (JWT), MySQL 8.4 LTS (InnoDB), Flyway,
Redis 7, Testcontainers, Docker Compose, GitHub Actions, springdoc (Swagger UI).

## Features
- **Double-entry ledger:** every transaction has balanced DEBIT and CREDIT entries posted atomically by a `SQL SECURITY DEFINER` MySQL stored procedure (`post_balanced_ledger_entries`), paired with a unique `(transaction_id, direction)` index and append-only `BEFORE UPDATE` / `BEFORE DELETE` triggers.
- **Safe transfers:** deterministic ascending-ID pessimistic row locks (`SELECT ... FOR UPDATE` individually by primary key), one `READ COMMITTED` ACID database transaction per transfer (`innodb_lock_wait_timeout = 10`, `innodb_rollback_on_timeout = ON`).
- **Idempotency:** `Idempotency-Key` header (`utf8mb4_0900_bin` `NO PAD`, case- and trailing-space-sensitive); atomic `INSERT` guarded by unique constraint `(user_id, idempotency_key)` so retries and parallel duplicates never move money twice.
- **Database-enforced invariants:** non-negative customer balances (`CHECK`), positive amounts (`CHECK`), generated-column unique index (`system_currency`) for one `SYSTEM` account per currency, append-only ledger triggers, and least-privilege runtime credentials (`ledger_app` has `SELECT`-only on `ledger_entries` and append-only `SELECT, INSERT` on `transactions` and `audit_log`).
- **Redis:** per-user rate limiting on money-moving endpoints; short-TTL balance cache (reads only, evicted post-commit).
- **Async statements:** CSV generated on a bounded thread pool (`statementExecutor`); poll for the result (`BINARY(16)` UUID job IDs, `LONGTEXT` CSV payload).
- **Reconciliation:** scheduled job and admin endpoint verifying balances against the ledger inside a `REPEATABLE READ` read-only snapshot.
- **Audit log, JWT auth with roles, consistent JSON errors, Swagger UI, Flyway migrations.**

## Architecture
```
Client (Swagger / curl)
   | HTTPS + JWT + Idempotency-Key
   v
+---------------------------- Spring Boot app ----------------------------+
| Filters:  JWT auth  ->  Redis rate limit                                |
| Controllers -> PaymentFacade (idempotency) -> TransferService (1 tx)    |
|   auth | accounts | transfers/deposits | statements | admin              |
| Background: statement worker (thread pool), reconciliation job          |
+---------------------+----------------------------+----------------------+
                      |                            |
                 MySQL 8.4 (InnoDB)              Redis 7
   users, accounts, transactions,         rate-limit counters,
   ledger_entries, idempotency_keys,      balance cache (reads only)
   audit_log, statement_jobs
```
Packages: `auth`, `account`, `ledger`, `transfer`, `idempotency`, `ratelimit`, `statement`, `recon`, `audit`, `config`, `common`.
The reasoning behind each choice is in [docs/DESIGN.md](docs/DESIGN.md).

## Data model
| Table | Purpose |
|---|---|
| `users` | email, BCrypt hash, role |
| `accounts` | owner, currency (`utf8mb4_0900_bin`), type (CUSTOMER/SYSTEM), generated `system_currency`, status, `balance` (minor units), `version` |
| `transactions` | one row per business operation (TRANSFER / DEPOSIT) |
| `ledger_entries` | immutable DEBIT/CREDIT lines with `balance_after` (writes only via `post_balanced_ledger_entries`) |
| `idempotency_keys` | unique (user, key), request hash, stored response |
| `audit_log` | who did what |
| `statement_jobs` | async statement requests (`BINARY(16)` UUID) and CSV results (`LONGTEXT`) |

Convention: `balance = SUM(credits) - SUM(debits)`. Money is `BIGINT` minor units (10050 = 100.50).

## Run it
Requirements: Docker (and JDK 17 + Maven if you run without Docker).

```bash
cp .env.example .env            # set MYSQL_*, JWT_SECRET (openssl rand -base64 32), ADMIN_*
docker compose up --build
# Swagger UI: http://localhost:8081/swagger-ui.html (APP_PORT defaults to 8081; MySQL host port defaults to 3308)
```

Without Docker for the app itself: start MySQL 8.4 (run `docker/mysql/init/01-init-users.sh` equivalent to create `ledger`, `ledger_migrator`, and `ledger_app`) and Redis 7 locally, then
`export JWT_SECRET=$(openssl rand -base64 32)` and `mvn spring-boot:run`.

### MySQL Workbench Connection
- **Connection Name:** `Payments Ledger (Docker MySQL 8.4)`
- **Hostname:** `127.0.0.1`
- **Port:** `3308` (configured via `MYSQL_HOST_PORT` in `.env`, avoiding conflict with local `3306` and other stacks on `3307`)
- **Username:** `ledger_migrator` (inspection/migrations) or `ledger_app` (restricted runtime user)
- **Default Schema:** `ledger`

## Try it
```bash
BASE=http://localhost:8081/api/v1
# two users
TOKEN_A=$(curl -s -X POST $BASE/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"alice@example.com","password":"password123"}' | sed -E 's/.*"token":"([^"]+)".*/\1/')
TOKEN_B=$(curl -s -X POST $BASE/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"bob@example.com","password":"password123"}' | sed -E 's/.*"token":"([^"]+)".*/\1/')

# accounts (note the ids in the responses)
curl -s -X POST $BASE/accounts -H "Authorization: Bearer $TOKEN_A" -H 'Content-Type: application/json' -d '{"currency":"INR"}'
curl -s -X POST $BASE/accounts -H "Authorization: Bearer $TOKEN_B" -H 'Content-Type: application/json' -d '{"currency":"INR"}'

# deposit 1,000.00 into Alice's account (id 4 here), then transfer 250.00 to Bob's (id 5)
curl -s -X POST $BASE/accounts/4/deposit -H "Authorization: Bearer $TOKEN_A" -H 'Idempotency-Key: dep-1' \
  -H 'Content-Type: application/json' -d '{"amount":100000}'
curl -s -i -X POST $BASE/transfers -H "Authorization: Bearer $TOKEN_A" -H 'Idempotency-Key: tr-1' \
  -H 'Content-Type: application/json' -d '{"fromAccountId":4,"toAccountId":5,"amount":25000,"currency":"INR"}'
# repeat the exact same command: 200 with "Idempotent-Replayed: true", no second transfer

curl -s $BASE/accounts/4/balance      -H "Authorization: Bearer $TOKEN_A"
curl -s $BASE/accounts/4/transactions -H "Authorization: Bearer $TOKEN_A"
```

## API
| Method | Path | Notes |
|---|---|---|
| POST | `/auth/register`, `/auth/login` | returns a JWT |
| POST | `/accounts` | open an account (`{"currency":"INR"}`) |
| GET | `/accounts`, `/accounts/{id}` | your accounts |
| GET | `/accounts/{id}/balance` | served from Redis when cached |
| GET | `/accounts/{id}/transactions?page=&size=` | ledger history, newest first |
| POST | `/accounts/{id}/deposit` | demo top-up; needs `Idempotency-Key` |
| POST | `/transfers` | needs `Idempotency-Key`; 201 new, 200 replay |
| POST | `/accounts/{id}/statements` | 202, returns a job id |
| GET | `/statements/{jobId}` | status and CSV |
| GET / POST | `/admin/reconciliation`, `/admin/reconciliation/run` | ADMIN only |

Errors are JSON: `{"code":"INSUFFICIENT_FUNDS","message":"...","timestamp":"..."}`.

## Tests
`mvn clean verify` (Docker required: tests start real `mysql:8.4` and `redis:7-alpine` with Testcontainers, applying Flyway as `ledger_migrator` and running the app as `ledger_app`).

| Test Suite | What it proves |
|---|---|
| `ConcurrentTransfersTest` | 100 concurrent transfers across 5 accounts: total money unchanged, no negative balance, reconciliation clean |
| `DeadlockTest` | 200 opposite-direction transfers (A->B, B->A) complete without deadlock |
| `IdempotencyTest` | 20 parallel requests with one key create exactly one transfer; key reuse with a different body is rejected |
| `RollbackTest` | insufficient funds / frozen account / wrong owner leave no partial writes; failed key can be retried |
| `LedgerIntegrityTest` | runtime `ledger_app` cannot directly INSERT/UPDATE/DELETE `ledger_entries`; migrator triggers reject UPDATE/DELETE; reconciliation passes and detects tampering |
| `SchemaValidationTest` | Hibernate entities match the MySQL Flyway schema (`ddl-auto=validate`) |
| `AccountAndCurrencyTest` | currency support, `system_currency` uniqueness, negative customer balance `CHECK`, overflow rollback |
| `TransferAndProcedureTest` | `balance_after` snapshots, invalid transfers, `post_balanced_ledger_entries` validation & rollback |
| `ConcurrencyAndLockingTest` | overspending prevention, concurrent deposits, lock wait timeout (`1205`) rollback, deadlock (`1213`) detection |
| `IdempotencyEdgeCasesTest` | case- and trailing-space-sensitive `utf8mb4_0900_bin` keys, multi-user key isolation, lost-response replay, concurrent cleanup |
| `RedisAndPlatformTest` | rate limiting (`429`), post-commit cache eviction, Redis fail-open, JWT/role auth, async CSV statements (`BINARY(16)` UUID), `Asia/Kolkata` vs `UTC` timestamps |
| `JwtServiceTest` | token round trip, tampering and wrong-key rejection (no Docker needed) |

Results from my machine (`mysql-migration` branch, 2026-12-29): **36 tests across 12 classes, all passing (`Failures: 0, Errors: 0, Skipped: 0`)**.

## Concurrency experiment
[docs/concurrency-experiment](docs/concurrency-experiment/README.md) contains the historical PostgreSQL `pgbench` experiment comparing ordered vs unordered locking.

## Limitations and future work
Single currency per transfer (no FX); no reversals/refunds; no real payment gateway; no refresh tokens; hot system-cash row on deposits;
fixed-window rate limiter; reconciliation job is not distributed-lock protected. Details in [docs/DESIGN.md](docs/DESIGN.md).
