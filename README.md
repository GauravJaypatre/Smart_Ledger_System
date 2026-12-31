# Payments & Ledger Service

[![CI](https://github.com/GauravJaypatre/Smart_Ledger_System/actions/workflows/ci.yml/badge.svg)](https://github.com/GauravJaypatre/Smart_Ledger_System/actions/workflows/ci.yml)

A double-entry payments and ledger backend built with Spring Boot 3.4, Java 17, MySQL 8.4 LTS (InnoDB), Flyway, and Redis 7. It guarantees atomic, concurrency-safe money movement, idempotent API retries, append-only auditability, asynchronous CSV statement exports, and snapshot-consistent ledger reconciliation.

> **Focus:** data correctness | **Style:** modular monolith

### Explain it in 60 seconds

This service moves money between accounts using double-entry bookkeeping, so every deposit or transfer creates a balanced DEBIT and CREDIT ledger pair rather than just overwriting a balance number. A non-transactional facade claims the client's `Idempotency-Key` first so duplicate retries return the original result or a conflict instead of moving money twice. The transfer itself runs inside one `READ COMMITTED` database transaction that locks the two account rows individually by primary key in ascending ID order to avoid deadlocks. Inside that transaction, a restricted MySQL stored procedure inserts both balanced ledger lines atomically while `BEFORE UPDATE` and `BEFORE DELETE` triggers keep history strictly append-only. Redis handles per-user rate limiting and short-lived balance read caching, and both fail open so correctness always lives in MySQL.

### Start here

- **What does the whole system look like?** Start at [Level 1: The 60-second picture](#level-1-the-60-second-picture).
- **How are Java packages and layers wired?** See [Level 2: Inside the app](#level-2-inside-the-app) and [Modules Breakdown](#modules-breakdown).
- **How does one transfer flow end to end and handle retries?** Follow [Level 3: One transfer, step by step](#level-3-one-transfer-step-by-step) and [How a transfer works, step by step](#how-a-transfer-works-step-by-step).
- **How is money kept correct in MySQL?** Check [Database Design](#database-design), [Design decisions at a glance](#design-decisions-at-a-glance), and [Where each guarantee is enforced](#where-each-guarantee-is-enforced).

---

## Table of Contents

- [Architecture Overview](#architecture-overview)
- [How a Transfer Works, Step by Step](#how-a-transfer-works-step-by-step)
- [Design Decisions at a Glance](#design-decisions-at-a-glance)
- [Where Each Guarantee Is Enforced](#where-each-guarantee-is-enforced)
- [Technology Stack](#technology-stack)
- [Modules Breakdown](#modules-breakdown)
- [Key Design Patterns](#key-design-patterns)
- [Database Design](#database-design)
- [Quick Start](#quick-start)
- [API Reference](#api-reference)
- [Security](#security)
- [Concurrency Control](#concurrency-control)
- [Environment Configuration](#environment-configuration)
- [Testing](#testing)
- [Troubleshooting](#troubleshooting)
- [Project Structure](#project-structure)
- [Limitations and Next Steps](#limitations-and-next-steps)
- [Glossary](#glossary)

---

## Architecture Overview

### Level 1: The 60-second picture

**How to read this:** Follow traffic from left to right. Clients hit the Spring Boot app on port `8081` (mapped to `8080` in Docker), pass stateless JWT and Redis rate-limit filters, and reach either the idempotent money-moving path or read/admin endpoints. MySQL (`127.0.0.1:3308` host, `3306` internal) owns every invariant; Redis (`6379`) is strictly ephemeral.

```text
+--------------------+     HTTP :8081 -> :8080 (JWT + Idempotency-Key)
| Client / Swagger   |----------------------------------------------------+
+--------------------+                                                    v
+--------------------------------------------------------------------------------------------------+
| Spring Boot App (Payments & Ledger Service, Java 17)                                             |
|                                                                                                  |
|  [JwtAuthFilter] -> [RateLimitFilter] -> [Controllers: auth, accounts, transfers, recon, stmt]   |
|                                                |                                                 |
|                                                +--> [PaymentFacade (no tx)]                      |
|                                                |       +--> [IdempotencyService]                 |
|                                                |       +--> [TransferService (1 READ COMMITTED)] |
|                                                |                                                 |
|                                                +--> [Background: StatementWorker, ReconJob]      |
+------------------------------------+------------------------------------+------------------------+
                                     | JDBC (ledger_app)                  | StringRedisTemplate
                                     v                                    v
+---------------------------------------------+   +------------------------------------------------+
| MySQL 8.4 LTS InnoDB (127.0.0.1:3308->3306) |   | Redis 7 (6379) - Fail-Open                     |
| - Flyway (ledger_migrator)                  |   | - Fixed-window rate limit (INCR + EXPIRE 70s)  |
| - Stored Proc: post_balanced_ledger_entries |   | - Read-only balance cache (30s TTL)            |
| - Append-only triggers + CHECK constraints  |   | - Evicted only via afterCommit()               |
+---------------------------------------------+   +------------------------------------------------+
```

### Level 2: Inside the app

**How to read this:** Each subgraph is one architectural layer inside the monolith, flowing from external clients on the left to persistence stores on the right. Notice that `PaymentFacade` sits outside the database transaction boundary of `TransferService`, while background workers bypass the web layer to update `statement_jobs` or audit the ledger.

```mermaid
flowchart LR
  subgraph CLIENT[Client]
    C[Swagger UI or curl]
  end

  subgraph SECURITY[Security]
    JF[JWT Auth Filter] --> RF[Redis Rate Limit Filter]
  end

  subgraph API[API layer]
    CT[REST Controllers]
  end

  subgraph BUSINESS[Business]
    PF[PaymentFacade] --> IS[IdempotencyService]
    PF --> TS[TransferService]
    BG[Async Statements and Recon]
  end

  subgraph DATA[Data]
    DB[(MySQL 8.4 InnoDB)]
    RD[(Redis 7)]
  end

  C --> JF
  RF --> CT
  CT --> PF
  CT --> BG
  IS --> DB
  TS --> DB
  TS --> RD
  BG --> DB
  RF --> RD

  classDef clientStyle fill:#cbd5e1,stroke:#334155,color:#1a202c;
  classDef secStyle fill:#fde68a,stroke:#b45309,color:#1a202c;
  classDef apiStyle fill:#bae6fd,stroke:#0369a1,color:#1a202c;
  classDef bizStyle fill:#bbf7d0,stroke:#15803d,color:#1a202c;
  classDef dataStyle fill:#ddd6fe,stroke:#6d28d9,color:#1a202c;

  class C clientStyle;
  class JF,RF secStyle;
  class CT apiStyle;
  class PF,IS,TS,BG bizStyle;
  class DB,RD dataStyle;
```

**Legend:** Slate = Client | Amber = Security filters | Sky = REST API | Mint = Business & background services | Lavender = MySQL & Redis stores.

### Level 3: One transfer, step by step

**How to read this:** Read top to bottom following the numbered arrows, which correspond 1-to-1 with [How a transfer works, step by step](#how-a-transfer-works-step-by-step). Notice that the idempotency claim happens before `TransferService` starts its transaction, while completion happens inside it. The second short diagram shows what happens when a client retries or reuses a key.

```mermaid
sequenceDiagram
  autonumber
  participant Client
  participant Filters
  participant PaymentFacade
  participant IdempotencyService
  participant TransferService
  participant MySQL
  participant Redis

  Client->>Filters: POST /api/v1/transfers with JWT and Idempotency-Key
  Filters->>Redis: INCR ratelimit key and check quota
  Filters->>PaymentFacade: Forward authenticated transfer request
  PaymentFacade->>IdempotencyService: Claim userId and key with SHA-256 hash
  IdempotencyService->>MySQL: INSERT IN_PROGRESS row in idempotency_keys
  PaymentFacade->>TransferService: Start single READ COMMITTED transaction
  TransferService->>MySQL: SELECT FOR UPDATE on both accounts in ascending id order
  TransferService->>MySQL: Save transaction and flush updated balances
  TransferService->>MySQL: CALL post_balanced_ledger_entries
  Note over MySQL: post_balanced_ledger_entries validates amount, currency, status, and balance_after, prevents duplicate posting, and inserts 1 DEBIT and 1 CREDIT atomically
  TransferService->>MySQL: Insert audit_log and mark idempotency COMPLETED
  MySQL-->>TransferService: COMMIT all changes atomically
  TransferService->>Redis: afterCommit evicts cached balances for both accounts
  TransferService-->>Client: HTTP 201 Created with TransactionResponse
```

```mermaid
sequenceDiagram
  autonumber
  participant Client
  participant PaymentFacade
  participant IdempotencyService
  participant MySQL

  Client->>PaymentFacade: Retry POST /api/v1/transfers with Idempotency-Key
  PaymentFacade->>IdempotencyService: begin userId, key, requestHash
  IdempotencyService->>MySQL: INSERT hits DuplicateKeyException then SELECT row
  alt Different requestHash
    MySQL-->>PaymentFacade: MISMATCH
    PaymentFacade-->>Client: HTTP 422 IDEMPOTENCY_KEY_REUSED
  else Still IN_PROGRESS
    MySQL-->>PaymentFacade: IN_PROGRESS
    PaymentFacade-->>Client: HTTP 409 REQUEST_IN_PROGRESS
  else Already COMPLETED
    MySQL-->>PaymentFacade: REPLAY stored JSON
    PaymentFacade-->>Client: HTTP 200 OK with Idempotent-Replayed true
  end
```

---

## How a Transfer Works, Step by Step

1. **Authenticate and rate-limit the request:** `JwtAuthFilter` parses the Bearer JWT into `AuthUser` and `RateLimitFilter` increments the per-user Redis counter (`60/min` default) — **Why:** unauthenticated or abusive bursts are stopped before touching MySQL.
2. **Validate and fingerprint the idempotency key:** `PaymentFacade` validates the `Idempotency-Key` length (`1..128`) and computes a SHA-256 hex digest of `TRANSFER|from|to|amount|currency` — **Why:** the same key must never silently execute a different payload.
3. **Claim the key outside the business transaction:** `IdempotencyService.begin()` deletes any abandoned `IN_PROGRESS` claim older than `300s` and inserts a new `IN_PROGRESS` row — **Why:** committing the claim immediately makes concurrent duplicate requests see `IN_PROGRESS` right away.
4. **Open one `READ COMMITTED` transaction:** `TransferService.transfer()` starts a single Spring-managed database transaction — **Why:** `READ COMMITTED` with explicit row locks avoids InnoDB next-key range locks while keeping all money writes atomic.
5. **Lock both accounts in ascending primary-key order:** `AccountRepository.lockById()` locks `Math.min(from, to)` first and `Math.max(from, to)` second using `SELECT ... FOR UPDATE` — **Why:** deterministic PK order prevents `A->B` vs `B->A` lock-order deadlocks regardless of SQL query planning.
6. **Run domain validations:** Checks positive amount, distinct accounts, caller ownership of `from`, `CUSTOMER` type of `to`, `ACTIVE` status on both, matching currency, and sufficient balance — **Why:** invalid transfers abort cleanly before writing any ledger rows.
7. **Persist transaction and flush new balances:** Saves `LedgerTransaction` (`saveAndFlush`), computes `Math.subtractExact` / `Math.addExact`, updates both entities, and calls `accounts.flush()` — **Why:** MySQL's `CHECK (balance >= 0)` runs immediately and the stored procedure sees the flushed rows.
8. **Invoke `post_balanced_ledger_entries`:** Calls the `SQL SECURITY DEFINER` MySQL stored procedure over the same transaction connection — **Why:** `ledger_app` has no `INSERT` privilege on `ledger_entries`, so the procedure atomically inserts 1 `DEBIT` and 1 `CREDIT` from one validated amount.
9. **Record audit trail and complete idempotency:** `AuditService.record()` inserts into `audit_log` and `IdempotencyService.complete()` updates the key to `COMPLETED` with `UTC_TIMESTAMP(6)` — **Why:** "money moved", "audit trail", and "key completed" commit or roll back together.
10. **Commit and evict Redis cache post-commit:** On commit, `BalanceCache.evictAfterCommit()` deletes `balance:{id}` for both accounts — **Why:** readers never cache stale pre-commit balances, and rollbacks never evict valid cache entries (while `PaymentFacade` releases the `IN_PROGRESS` claim for safe retry).

---

## Design Decisions at a Glance

| Decision | Why | Trade-off |
|---|---|---|
| **Double-entry ledger** | Every movement leaves an immutable `DEBIT` + `CREDIT` trail so balances can be mathematically proved. | Extra rows and joins; `accounts.balance` is a denormalized total verified by reconciliation. |
| **`BIGINT` minor units** | `10050` means `100.50`; avoids binary floating-point rounding drift and works with `Math.addExact`. | Cross-currency FX is unsupported; every account and transfer operates in one currency. |
| **Ordered PK `FOR UPDATE` locks** | Locking `min(id)` then `max(id)` by primary key acquires single-record InnoDB locks without AB/BA lock cycles. | High contention on a single `SYSTEM` account serializes deposits for that currency. |
| **Idempotency claim outside tx, completion inside tx** | Committing `IN_PROGRESS` early blocks parallel duplicates (`409`); completing inside the tx ties `COMPLETED` to the ledger commit. | Requires cleaning up abandoned `IN_PROGRESS` claims (`300s`) and old `COMPLETED` keys (`24h`). |
| **Stored procedure for balanced posting** | MySQL lacks deferred commit triggers; `post_balanced_ledger_entries` atomically inserts 1 `DEBIT` + 1 `CREDIT` in one statement. | Ties ledger writes to a MySQL stored routine; only binary two-leg entries are supported per transaction. |
| **Least-privilege DB users** | `ledger_migrator` owns DDL/procedures; runtime `ledger_app` has `SELECT`-only on `ledger_entries` and cannot edit `audit_log` or `transactions`. | Requires bootstrapping two database accounts before running the app or tests. |
| **Cache never authorizes transfers** | `BalanceCache` serves read endpoints only; `TransferService` always validates against the locked MySQL row. | A stale cache hit (`<= 30s`) can briefly appear on reads from external DB edits, never on transfers. |
| **Fail-open Redis** | If Redis is unreachable, `RateLimitFilter` and `BalanceCache` log a warning and fall through to MySQL. | Temporary loss of rate limiting and read caching during a Redis outage in exchange for uptime. |

---

## Where Each Guarantee Is Enforced

| Guarantee | Enforced by | Test that proves it |
|---|---|---|
| **Balanced `DEBIT` + `CREDIT` entries** | Database (`post_balanced_ledger_entries` + `uq_ledger_tx_direction`) & Java (`TransferService`) | [TransferAndProcedureTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/TransferAndProcedureTest.java), [LedgerIntegrityTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/LedgerIntegrityTest.java) |
| **Append-only `ledger_entries`** | Database (`trg_ledger_entries_no_update`, `trg_ledger_entries_no_delete`, `ledger_app` `SELECT`-only grant, `ON DELETE RESTRICT`) | [LedgerIntegrityTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/LedgerIntegrityTest.java) |
| **Non-negative customer balance** | Both (`TransferService` pre-check + MySQL `chk_balance_non_negative` & SP check) | [AccountAndCurrencyTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/AccountAndCurrencyTest.java), [ConcurrencyAndLockingTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/ConcurrencyAndLockingTest.java) |
| **One `SYSTEM` account per currency** | Database (`system_currency` generated column + `UNIQUE uq_system_account_currency`) | [AccountAndCurrencyTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/AccountAndCurrencyTest.java) |
| **No lost updates or overspending** | Both (`TransferService` `READ COMMITTED` + `AccountRepository.lockById` + `@Version`) | [ConcurrentTransfersTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/ConcurrentTransfersTest.java), [ConcurrencyAndLockingTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/ConcurrencyAndLockingTest.java) |
| **Ordered locking mitigates AB/BA deadlocks** | Java (`TransferService.lockAccounts`) & Database (`post_balanced_ledger_entries`) | [DeadlockTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/DeadlockTest.java) |
| **Lock wait timeout full rollback** | Database (`--innodb-rollback-on-timeout=ON`, `innodb_lock_wait_timeout=10`) & Java (`@Transactional`) | [ConcurrencyAndLockingTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/ConcurrencyAndLockingTest.java) |
| **Idempotent retries & case/space sensitivity** | Both (`IdempotencyService` + `uq_idempotency` + `utf8mb4_0900_bin` `NO PAD`) | [IdempotencyTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/IdempotencyTest.java), [IdempotencyEdgeCasesTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/IdempotencyEdgeCasesTest.java) |
| **Atomic rollback of partial writes** | Both (`@Transactional` + `PaymentFacade.release` + MySQL ACID InnoDB) | [RollbackTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/RollbackTest.java), [TransferAndProcedureTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/TransferAndProcedureTest.java) |
| **Ledger vs balance reconciliation** | Java (`ReconciliationService` in `REPEATABLE READ` read-only snapshot) | [LedgerIntegrityTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/LedgerIntegrityTest.java) |
| **Post-commit cache eviction & fail-open Redis** | Java (`BalanceCache.evictAfterCommit`, `try/catch` in `BalanceCache` & `RateLimitFilter`) | [RedisAndPlatformTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/RedisAndPlatformTest.java) |

---

## Technology Stack

| Category | Technology | Version | Purpose |
|---|---|---|---|
| Language | Java | 17 | Records, `Math.addExact`/`subtractExact`, `Instant`, `UUID` |
| Framework | Spring Boot | 3.4.0 | Web MVC (Tomcat), JPA, Security, JDBC, Scheduling, Async, Validation, Actuator |
| ORM | Hibernate ORM | 6.6.2.Final | Entity mapping, `@Version`, `@Lock(PESSIMISTIC_WRITE)`, `ddl-auto: none` |
| Primary Database | MySQL (InnoDB) | 8.4 LTS | ACID ledger storage, `CHECK`s, triggers, generated column index, stored procedure |
| JDBC Driver & Pool | MySQL Connector/J & HikariCP | Boot-managed | `connectionTimeZone=UTC`, `TRANSACTION_READ_COMMITTED`, lock wait timeout `10s` |
| Schema Migrations | Flyway (`flyway-core`, `flyway-mysql`) | Boot-managed | Versioned DDL/routines run under `ledger_migrator` |
| Cache & Rate Limit | Redis (`redis:7-alpine`) & Spring Data Redis | 7 | `StringRedisTemplate` rate-limit counters & read-only balance cache |
| Authentication | JJWT & Spring Security BCrypt | 0.12.6 | Stateless HS256 JWT tokens & BCrypt password hashing |
| API Docs | springdoc-openapi-starter-webmvc-ui | 2.7.0 | OpenAPI 3 specification & Swagger UI (`/swagger-ui.html`) |
| Testing | JUnit 5 & Testcontainers (`mysql`, `junit-jupiter`) | 1.20.4 | Real MySQL 8.4 + Redis 7 integration, concurrency, and schema validation tests |
| Build & Containers | Maven, Docker, Docker Compose, GitHub Actions | Maven 3.9 | Multi-stage JDK 17 build, local 3-service stack, CI pipeline |

---

## Modules Breakdown

### 1. `auth` ([src/main/java/com/example/ledger/auth](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/auth))
- **Responsibilities:** User registration, login, BCrypt password verification, HS256 JWT issuance/parsing, and injecting `AuthUser` (`userId`, `email`, `role`) into Spring Security.
- **Key Classes:** `AuthController`, `AuthService`, `JwtService`, `JwtAuthFilter`, `User`, `UserRepository`, `Role`.
- **Endpoints:** `POST /api/v1/auth/register`, `POST /api/v1/auth/login`.

### 2. `ratelimit` ([src/main/java/com/example/ledger/ratelimit](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/ratelimit))
- **Responsibilities:** Per-user fixed-window rate limiting on money-moving `POST` endpoints (`/api/v1/transfers` and `.../deposit`) backed by Redis `INCR` + `EXPIRE` (`70s`), failing open if Redis fails.
- **Key Classes:** `RateLimitFilter`.

### 3. `account` ([src/main/java/com/example/ledger/account](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/account))
- **Responsibilities:** Opening `CUSTOMER` accounts in supported currencies (`INR`, `USD`, `EUR`), listing caller accounts, serving cached balance reads (`balance:{accountId}`), and enforcing account ownership (`ADMIN` can read any).
- **Key Classes:** `AccountController`, `AccountService`, `Account`, `AccountRepository`, `BalanceCache`, `AccountStatus`, `AccountType`.
- **Endpoints:** `POST /api/v1/accounts`, `GET /api/v1/accounts`, `GET /api/v1/accounts/{id}`, `GET /api/v1/accounts/{id}/balance`, `GET /api/v1/accounts/{id}/transactions`.
- **Status Flow:** `ACTIVE` (default; `FROZEN` / `CLOSED` rejected for transfers and deposits).

### 4. `transfer` & `idempotency` ([transfer](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/transfer), [idempotency](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/idempotency))
- **Responsibilities:** Atomic idempotency claim/replay/release, SHA-256 request body hashing, ascending-PK pessimistic locking, balance updates, stored-procedure ledger posting, and 24-hour key purging.
- **Key Classes:** `TransferController`, `PaymentFacade`, `TransferService`, `IdempotencyService`, `IdempotencyContext`.
- **Endpoints:** `POST /api/v1/transfers`, `POST /api/v1/accounts/{id}/deposit`.

```mermaid
stateDiagram-v2
  [*] --> IN_PROGRESS: INSERT claimed
  IN_PROGRESS --> COMPLETED: Business tx commits
  IN_PROGRESS --> Released: Exception triggers release
  IN_PROGRESS --> Expired: Abandoned over 300s
  Released --> [*]
  Expired --> [*]
  COMPLETED --> [*]: Hourly purge after 24h
```

### 5. `ledger` & `audit` ([ledger](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/ledger), [audit](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/audit))
- **Responsibilities:** Double-entry domain entities (`LedgerTransaction`, `LedgerEntry`), paginated transaction history queries, and transactional `audit_log` writes.
- **Key Classes:** `LedgerTransaction`, `LedgerEntry`, `LedgerTransactionRepository`, `LedgerEntryRepository`, `AuditService`, `Direction`, `TxType`, `TxStatus`.

### 6. `statement` ([src/main/java/com/example/ledger/statement](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/statement))
- **Responsibilities:** Asynchronous CSV statement generation (up to `10,000` ledger rows) on a bounded `ThreadPoolTaskExecutor` (`statementExecutor`), returning `202 Accepted` immediately with a `UUID` job ID.
- **Key Classes:** `StatementController`, `StatementService`, `StatementWorker`, `StatementJob`, `StatementJobRepository`, `JobStatus`.
- **Endpoints:** `POST /api/v1/accounts/{id}/statements`, `GET /api/v1/statements/{jobId}`.

```mermaid
stateDiagram-v2
  [*] --> PENDING: Saved and committed
  PENDING --> RUNNING: Worker starts
  RUNNING --> DONE: CSV written
  RUNNING --> FAILED: Exception caught
  DONE --> [*]
  FAILED --> [*]
```

### 7. `recon` ([src/main/java/com/example/ledger/recon](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/recon))
- **Responsibilities:** Scheduled and admin-triggered ledger verification inside a `REPEATABLE READ` read-only snapshot.
- **Key Classes:** `AdminController`, `ReconciliationJob`, `ReconciliationService`, `ReconciliationResult`.
- **Endpoints:** `GET /api/v1/admin/reconciliation`, `POST /api/v1/admin/reconciliation/run`.

### 8. `config` & `common` ([config](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/config), [common](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/java/com/example/ledger/common))
- **Responsibilities:** Security, async pool, OpenAPI, admin bootstrap, uniform JSON error handling (`GlobalExceptionHandler`), `ApiException`, `Hashing`, and `PageResponse`.

---

## Key Design Patterns

### 1. Split-Transaction Idempotency (`PaymentFacade`)

`PaymentFacade` is intentionally non-`@Transactional` so `idempotency.begin()` commits before `TransferService` starts its transaction, and `release()` cleans up on failure:

```java
IdempotencyService.Outcome outcome = idempotency.begin(user.userId(), key, hash);
switch (outcome.state()) {
    case MISMATCH:
        throw ApiException.unprocessable("IDEMPOTENCY_KEY_REUSED",
                "This Idempotency-Key was already used with a different request");
    case IN_PROGRESS:
        throw ApiException.conflict("REQUEST_IN_PROGRESS",
                "A request with this Idempotency-Key is still being processed");
    case REPLAY:
        return new Result<>(parse(outcome.responseBody()), true);
    default:
        break; // CLAIMED: we own this key, run the operation
}
try {
    TransactionResponse response = action.apply(new IdempotencyContext(user.userId(), key));
    return new Result<>(response, false);
} catch (RuntimeException e) {
    idempotency.release(user.userId(), key); // allow the client to retry with the same key
    throw e;
}
```

### 2. Deterministic Ascending PK Locking + Atomic Stored Procedure (`TransferService` & `AccountRepository`)

```java
private Map<Long, Account> lockAccounts(long a, long b) {
    long firstId = Math.min(a, b);
    long secondId = Math.max(a, b);
    Account first = accounts.lockById(firstId)
            .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "One of the accounts does not exist"));
    if (firstId == secondId) {
        return Map.of(firstId, first);
    }
    Account second = accounts.lockById(secondId)
            .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "One of the accounts does not exist"));
    return Map.of(firstId, first, secondId, second);
}

private void postBalanced(LedgerTransaction tx, Account debitAccount, Account creditAccount, long amount) {
    long debitBalanceAfter = Math.subtractExact(debitAccount.getBalance(), amount);
    long creditBalanceAfter = Math.addExact(creditAccount.getBalance(), amount);
    debitAccount.setBalance(debitBalanceAfter);
    creditAccount.setBalance(creditBalanceAfter);
    accounts.flush();

    jdbc.update("CALL post_balanced_ledger_entries(?, ?, ?, ?, ?, ?)",
            tx.getId(), debitAccount.getId(), creditAccount.getId(), amount, debitBalanceAfter, creditBalanceAfter);
}
```

### 3. Post-Commit Redis Eviction (`BalanceCache`)

```java
public void evictAfterCommit(long... accountIds) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                for (long id : accountIds) {
                    evict(id);
                }
            }
        });
    } else {
        for (long id : accountIds) {
            evict(id);
        }
    }
}
```

---

## Database Design

### Entity-Relationship Diagram

```mermaid
erDiagram
  users ||--o{ accounts : owns
  users ||--o{ transactions : creates
  users ||--o{ idempotency_keys : claims
  users ||--o{ statement_jobs : requests
  accounts ||--o{ ledger_entries : records
  accounts ||--o{ statement_jobs : summarizes
  transactions ||--o{ ledger_entries : contains

  users {
    bigint id PK
    varchar email UK
    varchar password_hash
    varchar role
    datetime created_at
  }

  accounts {
    bigint id PK
    bigint user_id FK
    varchar currency
    varchar type
    varchar status
    bigint balance
    bigint version
    varchar system_currency UK
    datetime created_at
  }

  transactions {
    bigint id PK
    varchar type
    varchar status
    varchar reference UK
    bigint created_by FK
    datetime created_at
  }

  ledger_entries {
    bigint id PK
    bigint transaction_id FK
    bigint account_id FK
    varchar direction
    bigint amount
    bigint balance_after
    datetime created_at
  }

  idempotency_keys {
    bigint id PK
    bigint user_id FK
    varchar idempotency_key UK
    varchar request_hash
    varchar status
    mediumtext response_body
    datetime created_at
    datetime completed_at
  }

  audit_log {
    bigint id PK
    bigint actor_id
    varchar action
    varchar entity
    bigint entity_id
    text details
    datetime created_at
  }

  statement_jobs {
    binary id PK
    bigint account_id FK
    bigint requested_by FK
    varchar status
    longtext content
    text error
    datetime created_at
    datetime completed_at
  }
```

### Key MySQL 8.4 Mechanisms ([V1__init.sql](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/resources/db/migration/V1__init.sql))

- **Atomic Double-Entry Posting (`post_balanced_ledger_entries`):** `SQL SECURITY DEFINER` procedure participating in the caller's Spring transaction (no `COMMIT`/`ROLLBACK`). Validates `p_amount > 0`, distinct accounts, locks `transactions` and both `accounts` in ascending PK order, checks currencies/types/statuses/`balance_after` equality with flushed `accounts.balance`, rejects already-posted transactions, and inserts both `DEBIT` and `CREDIT` rows in one `INSERT` statement (backed by `UNIQUE INDEX uq_ledger_tx_direction (transaction_id, direction)`).
- **Append-Only Ledger Triggers:** `trg_ledger_entries_no_update` (`BEFORE UPDATE`) and `trg_ledger_entries_no_delete` (`BEFORE DELETE`) raise `SIGNAL SQLSTATE '45000'` with `'ledger_entries is append-only ...'`. Foreign keys use `ON DELETE RESTRICT ON UPDATE RESTRICT`.
- **One `SYSTEM` Account per Currency:** Stored generated column `system_currency` (`CASE WHEN type = 'SYSTEM' THEN currency ELSE NULL END`) with `UNIQUE INDEX uq_system_account_currency (system_currency)`. Seeded with `INR`, `USD`, and `EUR` `SYSTEM` accounts.
- **`CHECK` Constraints:** `chk_balance_non_negative` (`type = 'SYSTEM' OR balance >= 0`), `chk_entries_amount` (`amount > 0`), `chk_owner`, and enum checks on `role`, `type`, `status`, `direction`.
- **Binary Collations (`utf8mb4_0900_bin`, `NO PAD`):** Applied to `users.password_hash`, `accounts.currency`, `accounts.system_currency`, `transactions.reference`, `idempotency_keys.idempotency_key`, and `idempotency_keys.request_hash` so keys differing only by case or trailing spaces remain distinct.
- **Two-User Privilege Model:**
  - `ledger_migrator`: Used by Flyway (`ALL PRIVILEGES ON ledger.* WITH GRANT OPTION`).
  - `ledger_app`: Used by HikariCP at runtime (`SELECT` only + `EXECUTE` on `post_balanced_ledger_entries` for `ledger_entries`; `SELECT, INSERT` on `users`, `transactions`, `audit_log`; `SELECT, INSERT, UPDATE` on `accounts`, `statement_jobs`; `SELECT, INSERT, UPDATE, DELETE` on `idempotency_keys`).
- **UTC & Session Settings:** Columns use `DATETIME(6)` UTC (`--default-time-zone=+00:00`, `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&preserveInstants=true`, `hibernate.jdbc.time_zone: UTC`). Hikari sets `TRANSACTION_READ_COMMITTED` and `SET SESSION innodb_lock_wait_timeout = 10, SESSION time_zone = '+00:00'`, while MySQL runs with `--innodb-rollback-on-timeout=ON`.

---

## Quick Start

### Prerequisites
- **Docker & Docker Compose** (JDK 17 + Maven 3.9+ if building or running tests outside Docker)

### Run with Docker Compose

```bash
git clone https://github.com/GauravJaypatre/Smart_Ledger_System.git
cd Smart_Ledger_System
cp .env.example .env
# Edit .env: set MYSQL_ROOT_PASSWORD, MYSQL_MIGRATOR_PASSWORD, MYSQL_APP_PASSWORD,
# JWT_SECRET (generate with: openssl rand -base64 32), ADMIN_EMAIL, ADMIN_PASSWORD
docker compose up --build
```

- **App Base URL:** `http://localhost:8081/api/v1` (`APP_PORT` defaults to `8081`, mapped to container port `8080`)
- **Health Endpoint:** `http://localhost:8081/actuator/health`
- **Swagger UI:** `http://localhost:8081/swagger-ui.html`
- **MySQL Host Port:** `127.0.0.1:3308` (`MYSQL_HOST_PORT` defaults to `3308`, mapped to container port `3306`)
- **Redis Host Port:** `localhost:6379`

### MySQL Workbench Connection
- **Hostname:** `127.0.0.1` | **Port:** `3308` | **Schema:** `ledger`
- **Username:** `ledger_migrator` (schema inspection) or `ledger_app` (restricted runtime user)

### cURL Walkthrough

```bash
BASE=http://localhost:8081/api/v1

# 1. Register two users
TOKEN_A=$(curl -s -X POST $BASE/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"alice@example.com","password":"password123"}' | sed -E 's/.*"token":"([^"]+)".*/\1/')
TOKEN_B=$(curl -s -X POST $BASE/auth/register -H 'Content-Type: application/json' \
  -d '{"email":"bob@example.com","password":"password123"}' | sed -E 's/.*"token":"([^"]+)".*/\1/')

# 2. Open INR customer accounts (ids 4 and 5 after the 3 seeded SYSTEM accounts)
curl -s -X POST $BASE/accounts -H "Authorization: Bearer $TOKEN_A" -H 'Content-Type: application/json' -d '{"currency":"INR"}'
curl -s -X POST $BASE/accounts -H "Authorization: Bearer $TOKEN_B" -H 'Content-Type: application/json' -d '{"currency":"INR"}'

# 3. Deposit 1,000.00 INR (100000 minor units) into Alice's account
curl -s -X POST $BASE/accounts/4/deposit -H "Authorization: Bearer $TOKEN_A" -H 'Idempotency-Key: dep-1' \
  -H 'Content-Type: application/json' -d '{"amount":100000}'

# 4. Transfer 250.00 INR (25000 minor units) from Alice to Bob (HTTP 201)
curl -s -i -X POST $BASE/transfers -H "Authorization: Bearer $TOKEN_A" -H 'Idempotency-Key: tr-1' \
  -H 'Content-Type: application/json' -d '{"fromAccountId":4,"toAccountId":5,"amount":25000,"currency":"INR"}'

# 5. Replay the exact same transfer (HTTP 200, Idempotent-Replayed: true, no second debit)
curl -s -i -X POST $BASE/transfers -H "Authorization: Bearer $TOKEN_A" -H 'Idempotency-Key: tr-1' \
  -H 'Content-Type: application/json' -d '{"fromAccountId":4,"toAccountId":5,"amount":25000,"currency":"INR"}'

# 6. Check cached balance and ledger history
curl -s $BASE/accounts/4/balance      -H "Authorization: Bearer $TOKEN_A"
curl -s $BASE/accounts/4/transactions -H "Authorization: Bearer $TOKEN_A"
```

---

## API Reference

All endpoints except `/api/v1/auth/**`, `/swagger-ui/**`, `/swagger-ui.html`, `/v3/api-docs/**`, and `/actuator/health/**` require `Authorization: Bearer <token>`.

| Method | Path | Request Body / Headers | Response Body (HTTP Status) |
|---|---|---|---|
| `POST` | `/api/v1/auth/register` | `{"email":"alice@example.com","password":"password123"}` | `{"token":"...","userId":2,"role":"USER"}` (`201`) |
| `POST` | `/api/v1/auth/login` | `{"email":"alice@example.com","password":"password123"}` | `{"token":"...","userId":2,"role":"USER"}` (`200`) |
| `POST` | `/api/v1/accounts` | `{"currency":"INR"}` | `{"id":4,"currency":"INR","type":"CUSTOMER","status":"ACTIVE","balance":0,"createdAt":"..."}` (`201`) |
| `GET` | `/api/v1/accounts` | — | `[AccountResponse, ...]` (`200`) |
| `GET` | `/api/v1/accounts/{id}` | — | `AccountResponse` (`200`) |
| `GET` | `/api/v1/accounts/{id}/balance` | — | `{"accountId":4,"balance":75000,"currency":"INR","cached":true}` (`200`) |
| `GET` | `/api/v1/accounts/{id}/transactions?page=0&size=20` | — | `{"content":[{"id":3,"transactionId":2,"direction":"DEBIT","amount":25000,"balanceAfter":75000,"createdAt":"..."}],"page":0,"size":20,"totalElements":2,"totalPages":1}` (`200`) |
| `POST` | `/api/v1/accounts/{id}/deposit` | Header `Idempotency-Key`; Body `{"amount":100000}` | `{"transactionId":1,"reference":"...","type":"DEPOSIT","status":"COMPLETED","fromAccountId":1,"toAccountId":4,"amount":100000,"currency":"INR","createdAt":"..."}` (`201` new / `200` replay) |
| `POST` | `/api/v1/transfers` | Header `Idempotency-Key`; Body `{"fromAccountId":4,"toAccountId":5,"amount":25000,"currency":"INR"}` | `TransactionResponse` + header `Idempotent-Replayed: false\|true` (`201` new / `200` replay) |
| `POST` | `/api/v1/accounts/{id}/statements` | — | `{"jobId":"...","accountId":4,"status":"PENDING","createdAt":"..."}` (`202`) |
| `GET` | `/api/v1/statements/{jobId}` | — | `{"jobId":"...","accountId":4,"status":"DONE","csv":"entry_id,...","createdAt":"...","completedAt":"..."}` (`200`) |
| `GET` | `/api/v1/admin/reconciliation` | `ADMIN` role | `{"ranAt":"...","accountsChecked":5,"mismatchedAccountIds":[],"unbalancedTransactionIds":[],"totalDebits":125000,"totalCredits":125000,"ok":true}` (`200`) |
| `POST` | `/api/v1/admin/reconciliation/run` | `ADMIN` role | `ReconciliationResult` (`200`) |

### Error Codes (`ErrorResponse`: `{"code":"...","message":"...","timestamp":"..."}`)

| HTTP Status | `code` | When |
|---|---|---|
| `400` | `VALIDATION_FAILED` | Bean validation failure on request DTO |
| `400` | `MISSING_HEADER` | Missing `Idempotency-Key` header |
| `400` | `MALFORMED_REQUEST` | Unreadable JSON or invalid path parameter type |
| `400` | `INVALID_IDEMPOTENCY_KEY` | Blank or `> 128` character `Idempotency-Key` |
| `400` | `INVALID_AMOUNT` | Transfer or deposit amount `<= 0` |
| `400` | `SAME_ACCOUNT` | Source and destination account IDs match |
| `400` | `INVALID_DESTINATION` | Transfer destination or deposit target is not a `CUSTOMER` account |
| `400` | `UNSUPPORTED_CURRENCY` | No `SYSTEM` account exists for the requested currency |
| `400` | `CURRENCY_MISMATCH` | Source, destination, and request currencies do not match |
| `401` | `UNAUTHORIZED` / `BAD_CREDENTIALS` | Missing/invalid JWT or wrong login email/password |
| `403` | `FORBIDDEN` / `NOT_ACCOUNT_OWNER` / `NOT_JOB_OWNER` | Non-admin on `/api/v1/admin/**`, or accessing another user's account/job |
| `404` | `ACCOUNT_NOT_FOUND` / `JOB_NOT_FOUND` | Account or statement job ID does not exist |
| `409` | `EMAIL_TAKEN` / `REQUEST_IN_PROGRESS` / `CONCURRENT_MODIFICATION` / `DATA_INTEGRITY` | Duplicate email, concurrent active idempotency claim, `@Version` conflict, or DB constraint (`1062`/`3819`/`1451`/`1452`) |
| `422` | `INSUFFICIENT_FUNDS` / `ACCOUNT_NOT_ACTIVE` / `IDEMPOTENCY_KEY_REUSED` | Balance too low, `FROZEN`/`CLOSED` account, or key reused with different payload |
| `429` | `RATE_LIMITED` | Per-user `POST` rate limit exceeded (`Retry-After: 60`) |
| `503` | `LOCK_TIMEOUT` | InnoDB lock wait timeout (`1205`) or deadlock (`1213`) |
| `500` | `INTERNAL_ERROR` | Unexpected unhandled server error |

---

## Security

- **Stateless JWT (HS256):** Signed using `JWT_SECRET` (Base64-encoded, minimum 256 bits enforced by `Keys.hmacShaKeyFor`).
- **Password Hashing:** `BCryptPasswordEncoder` with normalized lowercase trimmed emails.
- **Role-Based Access & Ownership:** `USER` and `ADMIN` roles; `/api/v1/admin/**` requires `ROLE_ADMIN`; accounts, transfers, deposits, and statement jobs verify ownership in the service layer.
- **Database Credential Isolation:** Runtime datasource runs as `ledger_app` (cannot alter schema or modify/delete `ledger_entries`, `transactions`, `audit_log`, `users`, `accounts`, or `statement_jobs`).

---

## Concurrency Control

- **Transfer Isolation:** `TransferService` sets `@Transactional(isolation = Isolation.READ_COMMITTED)` and Hikari sets `TRANSACTION_READ_COMMITTED` plus `SET SESSION innodb_lock_wait_timeout = 10`.
- **Deterministic Ascending PK Locking:** `AccountRepository.lockById` locks `Math.min(a, b)` then `Math.max(a, b)` via `SELECT ... FROM accounts WHERE id = ? FOR UPDATE`, acquiring InnoDB single-record PK locks (`type=const`, `key=PRIMARY`) with no range/gap locks.
- **Deposit Scalar Lookups:** `findCurrencyById` and `findIdByTypeAndCurrency` return scalars before locking so Hibernate's persistence context never caches stale account balances prior to `FOR UPDATE`.
- **Full Rollback on Timeout:** `--innodb-rollback-on-timeout=ON` combined with Spring `@Transactional` guarantees a `1205` lock wait timeout rolls back the entire transaction cleanly (`503 LOCK_TIMEOUT`), rather than rolling back only the last statement.
- **Optimistic Locking Backstop:** `@Version` on `Account` protects any non-locked update path against lost updates.
- **Reconciliation Isolation:** `ReconciliationService.run()` executes under `Isolation.REPEATABLE_READ` (`readOnly = true`) for a consistent snapshot while transfers continue committing.

---

## Environment Configuration

Defined in [.env.example](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/.env.example) and [application.yml](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/main/resources/application.yml):

| Variable | Default / Example | Purpose |
|---|---|---|
| `MYSQL_ROOT_PASSWORD` | Required in `.env` | Root password used by `mysql:8.4` container and `01-init-users.sh` |
| `MYSQL_MIGRATOR_PASSWORD` | Required in `.env` | Password for `ledger_migrator` (Flyway) |
| `MYSQL_APP_PASSWORD` | Required in `.env` | Password for `ledger_app` (runtime datasource) |
| `MYSQL_HOST_PORT` | `3308` | Host port mapped to container MySQL `3306` |
| `APP_PORT` | `8081` | Host port mapped to container app `8080` |
| `JWT_SECRET` | Required (Base64 >= 32 bytes) | HS256 JWT signing key |
| `ADMIN_EMAIL` / `ADMIN_PASSWORD` | Optional | Seeds initial `ADMIN` user on startup if both are non-blank |
| `DB_URL` | `jdbc:mysql://localhost:3308/ledger?...` | JDBC URL with UTC timezone & UTF-8 parameters |
| `REDIS_HOST` / `REDIS_PORT` | `localhost` / `6379` | Redis endpoint (`redis` inside Docker Compose) |

---

## Testing

Run the full build and integration suite with Docker running:

```bash
mvn -B clean verify
```

| Test Class | Tests | What It Proves |
|---|---:|---|
| [AccountAndCurrencyTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/AccountAndCurrencyTest.java) | 5 | Multi-account currency support (`INR`/`USD`/`EUR`), `system_currency` uniqueness, negative customer balance `CHECK`, overflow rollback |
| [ConcurrencyAndLockingTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/ConcurrencyAndLockingTest.java) | 8 | Repeated (`3x`) 25-thread overspending prevention, 24 concurrent deposits, `1205` lock timeout rollback, `1213` deadlock detection, `@Version` optimistic locking |
| [ConcurrentTransfersTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/ConcurrentTransfersTest.java) | 1 | 100 concurrent transfers across 5 accounts: total money conserved, non-negative balances, reconciliation clean |
| [DeadlockTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/DeadlockTest.java) | 1 | 200 opposite-direction transfers (`A->B`, `B->A`) complete without deadlock |
| [IdempotencyEdgeCasesTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/IdempotencyEdgeCasesTest.java) | 2 | Case- and trailing-space-sensitive `utf8mb4_0900_bin` keys, lost-response replay, concurrent cleanup vs active keys |
| [IdempotencyTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/IdempotencyTest.java) | 2 | 20 parallel duplicate requests execute 1 transfer; different payload with same key returns `422` |
| [JwtServiceTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/JwtServiceTest.java) | 3 | JWT round trip, tampered payload rejection, wrong-key rejection (unit test, no Docker) |
| [LedgerIntegrityTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/LedgerIntegrityTest.java) | 6 | `ledger_app` privilege limits on all 7 tables, `BEFORE UPDATE/DELETE` triggers, isolated 0/1/unequal/duplicate reconciliation anomalies |
| [RedisAndPlatformTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/RedisAndPlatformTest.java) | 7 | Post-commit cache eviction, rollback non-eviction, TTL expiry, concurrent reads, fail-open Redis, rate limiting `429`, JWT/ADMIN auth, async CSV statements, `Asia/Kolkata` vs `UTC` |
| [RollbackTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/RollbackTest.java) | 3 | Insufficient funds + key retry, frozen account rejection, non-owner rejection |
| [SchemaValidationTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/SchemaValidationTest.java) | 1 | Hibernate `ddl-auto=validate` matches MySQL Flyway schema |
| [TransferAndProcedureTest](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/java/com/example/ledger/TransferAndProcedureTest.java) | 4 | `balance_after` snapshots, validation errors, `post_balanced_ledger_entries` rejections, rollback after procedure/audit/idempotency |

**Verified results:** **43 tests across 12 classes, all passing (`Failures: 0, Errors: 0, Skipped: 0`), 2026-12-31.**

---

## Troubleshooting

- **Port conflict (`3306`/`3307`/`3308` or `8080`/`8081`):** Adjust `MYSQL_HOST_PORT` or `APP_PORT` in `.env` so they do not collide with a local MySQL or another service.
- **MySQL not healthy yet on startup:** `app` depends on `mysql: service_healthy`; wait up to ~30s on first volume initialization while `01-init-users.sh` creates `ledger_migrator` and `ledger_app`.
- **Failed Flyway migration on MySQL:** MySQL DDL statements (`CREATE TABLE`, `CREATE TRIGGER`, `CREATE PROCEDURE`) are **not transactional**; a mid-migration failure can leave partial objects. Run `docker compose down -v` and fix the migration before restarting.
- **`503 LOCK_TIMEOUT`:** Caused by InnoDB lock wait timeout (`10s`) or deadlock (`1213`) under heavy row contention; safe for the client to retry with the same `Idempotency-Key`.
- **`429 RATE_LIMITED`:** Exceeded `app.rate-limit.per-minute` (`60` default) on `POST /transfers` or `.../deposit`; wait for the `Retry-After: 60` window.
- **Startup failure for `JWT_SECRET` or `WeakKeyException`:** `JWT_SECRET` is missing or decodes to fewer than 32 bytes (256 bits); generate one with `openssl rand -base64 32`.
- **Testcontainers failure (`Could not find a valid Docker environment`):** Ensure Docker Desktop is running; [docker-java.properties](file:///d:/Main%20Projects/Payments%20Ledger%20Service/payments-ledger-service/src/test/resources/docker-java.properties) pins `api.version=1.44` for Docker Engine 29+.

---

## Project Structure

```text
payments-ledger-service/
├── .github/workflows/ci.yml              # GitHub Actions CI running mvn -B verify
├── docker/mysql/init/01-init-users.sh    # Creates ledger DB, ledger_migrator, ledger_app
├── docs/DESIGN.md                        # Architecture decisions and trade-off notes
├── src/main/java/com/example/ledger/
│   ├── LedgerApplication.java            # Spring Boot entry point
│   ├── account/                          # Accounts, ordered PK locking, Redis BalanceCache
│   ├── audit/                            # Transactional audit_log writer
│   ├── auth/                             # Registration, login, BCrypt, HS256 JWT filter
│   ├── common/                           # ApiException, GlobalExceptionHandler, Hashing, paging
│   ├── config/                           # SecurityFilterChain, AsyncConfig, OpenApiConfig, AdminBootstrap
│   ├── idempotency/                      # Atomic key claim, complete, release, 24h purge
│   ├── ledger/                           # LedgerTransaction and LedgerEntry entities/repositories
│   ├── ratelimit/                        # Redis fixed-window RateLimitFilter
│   ├── recon/                            # REPEATABLE READ ReconciliationService & scheduled job
│   ├── statement/                        # Async CSV StatementWorker and job endpoints
│   └── transfer/                         # PaymentFacade and single-tx TransferService
├── src/main/resources/
│   ├── application.yml                   # Hikari READ COMMITTED, Flyway migrator, Redis, JWT config
│   └── db/migration/V1__init.sql         # MySQL 8.4 schema, triggers, SP, seed accounts, grants
├── src/test/
│   ├── java/com/example/ledger/          # 12 unit & Testcontainers MySQL/Redis test suites
│   └── resources/                        # docker-java.properties & test-mysql-init.sql
├── .env.example                          # Environment variable template
├── docker-compose.yml                    # MySQL 8.4, Redis 7, and Spring Boot app stack
├── Dockerfile                            # Multi-stage Maven 3.9 / Temurin 17 JRE image
├── pom.xml                               # Maven dependencies (Spring Boot 3.4, MySQL, Flyway, Redis)
└── README.md                             # Project documentation and visual architecture
```

---

## Limitations and Next Steps

- **Single currency per transfer:** No FX conversion (`CURRENCY_MISMATCH` rejected).
- **No reversals or refunds:** Corrections would require new compensating double-entry transactions, never edits.
- **Demo deposit endpoint:** `POST /accounts/{id}/deposit` simulates external cash-in from a single `SYSTEM` account per currency, which serializes concurrent deposits on that currency's `SYSTEM` row (scale fix: sharded `SYSTEM` accounts).
- **Fixed-window rate limiter:** A burst straddling a minute boundary can briefly reach `2x` the limit (fix: sliding window or token bucket in Redis Lua).
- **Single-node scheduling:** `ReconciliationJob` and `IdempotencyService.purgeOldKeys()` are not protected by a distributed lock (fix: ShedLock for multi-instance deployments).
- **No refresh tokens or outbox:** JWT access tokens have a `60m` expiry with no refresh flow; statements store CSV text in `statement_jobs.content` rather than object storage.

---

## Glossary

- **Double-entry:** Recording every financial event as balanced `DEBIT` and `CREDIT` entries whose amounts sum to zero rather than overwriting a balance alone.
- **Ledger:** An append-only historical log of `DEBIT` and `CREDIT` entries from which any account balance can be derived (`SUM(credits) - SUM(debits)`).
- **Idempotency:** Guaranteeing that retrying the exact same request (with the same `Idempotency-Key`) produces the same outcome without repeating the money movement.
- **Pessimistic lock:** Acquiring an exclusive database row lock (`SELECT ... FOR UPDATE`) before reading and updating balances so concurrent transactions wait in line instead of conflicting.
- **Isolation level:** Database concurrency rules controlling what a transaction can see (`READ COMMITTED` sees latest committed rows for transfers; `REPEATABLE READ` gives reconciliation a frozen snapshot).
- **Reconciliation:** Auditing stored account balances against the sum of their ledger entries and checking that total debits equal total credits.
