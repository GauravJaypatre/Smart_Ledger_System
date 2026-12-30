# Design decisions and trade-offs

Each section: what was decided, why, and what it costs. Be ready to explain every one of these.

## 1. Double-entry ledger
Every money movement is a `transactions` row plus a balanced pair of immutable `ledger_entries` (DEBIT and CREDIT) that sum to zero.
Convention: `balance = SUM(credits) - SUM(debits)`. A deposit is DEBIT system cash / CREDIT customer; a transfer is DEBIT sender / CREDIT receiver.
- Why: the entries are an audit trail and let us *prove* balances (reconciliation). A bare `balance` column cannot explain itself.
- Cost: more rows and joins; the `accounts.balance` column is a deliberate denormalisation that must be kept in sync (reconciliation checks it).

## 2. Money is BIGINT minor units
`10050` means INR 100.50. No floating point, no rounding surprises. Currency is a 3-letter code (`VARCHAR(3) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin`); cross-currency transfers are rejected (no FX in this version).

## 3. Concurrency: pessimistic row locks in a fixed order
A transfer locks both account rows individually by primary key (`PESSIMISTIC_WRITE`, i.e. `SELECT ... FROM accounts WHERE id = ? FOR UPDATE`) **in ascending id order** (`Math.min(a, b)` then `Math.max(a, b)`), validates, writes the transaction, flushes updated balances, calls `post_balanced_ledger_entries`, and commits under `READ COMMITTED`.
- Why pessimistic: contention on a hot account is expected; retrying optimistic failures would waste work and is awkward for money.
- Why individual PK locks in ascending order: `WHERE id = ? FOR UPDATE` produces an InnoDB `const` primary-key single-record lock (no gap/next-key range lock under `READ COMMITTED`) and avoids AB/BA lock-order cycles on application transfer paths regardless of query optimizer choices. (Note: ordered locking mitigates AB/BA deadlocks along application paths; MySQL deadlock detection `1213` and `GlobalExceptionHandler` `503 LOCK_TIMEOUT` remain active safeguards.)
- `@Version` on `Account` is a second line of defence for any path that forgets to take the lock.
- Trap avoided: accounts are never loaded before the lock query in the same transaction (a managed entity would keep a stale balance after the lock is granted). Deposits use scalar lookups for that reason.
- Lock timeout safety: HikariCP sets `TRANSACTION_READ_COMMITTED`, `SET SESSION innodb_lock_wait_timeout = 10`, and `SET SESSION time_zone = '+00:00'`, while MySQL runs with `--innodb-rollback-on-timeout=ON` so a lock timeout rolls back the entire transaction rather than only the last statement.
- Cost: the single system cash account per currency is a hot row, so deposits serialise on it. Fix at scale: several system accounts per currency, or batch deposits.

## 4. Invariants enforced by MySQL 8.4 (and how this differs from PostgreSQL)
- `CHECK (balance >= 0)` for customer accounts; `CHECK (amount > 0)`.
- One `SYSTEM` account per currency: MySQL lacks PostgreSQL partial unique indexes (`WHERE type = 'SYSTEM'`), so `accounts` defines a stored generated column `system_currency` (`CASE WHEN type = 'SYSTEM' THEN currency ELSE NULL END`) with `UNIQUE INDEX uq_system_account_currency (system_currency)`. Multiple `NULL`s are allowed for `CUSTOMER` rows, while duplicate `SYSTEM` currencies are rejected.
- `ledger_entries` is append-only: `BEFORE UPDATE` and `BEFORE DELETE` triggers raise `SIGNAL SQLSTATE '45000'` with `'ledger_entries is append-only'`.
- **Atomic balanced posting vs. PostgreSQL deferred triggers:** MySQL does not support `DEFERRABLE INITIALLY DEFERRED` constraint triggers that validate `SUM(DEBIT) = SUM(CREDIT)` at `COMMIT` time. Instead:
  1. Flyway migrates as `ledger_migrator`, while the runtime application connects as `ledger_app`, which has **only `SELECT`** on `ledger_entries` (no direct `INSERT`, `UPDATE`, or `DELETE`), `SELECT, INSERT` on `users`/`transactions`/`audit_log`, `SELECT, INSERT, UPDATE` on `accounts`/`statement_jobs`, `SELECT, INSERT, UPDATE, DELETE` on `idempotency_keys`, and **`EXECUTE`** on `post_balanced_ledger_entries`.
  2. `post_balanced_ledger_entries` (`SQL SECURITY DEFINER`) runs inside the Spring-managed transaction (no `COMMIT`/`ROLLBACK`), locks the transaction and accounts in ascending ID order, validates currencies/statuses/amounts/`balance_after` snapshots, prevents duplicate posting (backed by `UNIQUE INDEX uq_ledger_tx_direction (transaction_id, direction)`), and inserts both `DEBIT` and `CREDIT` rows from the same validated amount in a **single atomic `INSERT` statement**.
  - Note: this guarantees atomic balanced posting per transfer/deposit rather than PostgreSQL's arbitrary multi-statement deferred `COMMIT`-time check.

## 5. Idempotency (safe retries)
Client sends `Idempotency-Key` (`VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin`, `NO PAD` for exact case- and trailing-space-sensitive matching). `begin()` claims it with a normal `INSERT` protected by `UNIQUE (user_id, idempotency_key)` and catches Spring's `DuplicateKeyException` (MySQL `1062`) without suppressing unrelated database errors.
- Same key, same request, finished: the stored response is replayed (HTTP 200, `Idempotent-Replayed: true`), no new money movement.
- Same key, still running: 409. Same key, different request: 422.
- The key is marked COMPLETED *inside* the business transaction (`UTC_TIMESTAMP(6)`), so "done" and "money moved" commit atomically.
- On failure the claim is released so the client can retry the same key. A claim abandoned by a crashed process expires (default 5 min).
- Cost: stored responses and a periodic purge of old keys.

## 6. Redis: used where it is safe
- Rate limit: fixed-window counter per user (`INCR` + `EXPIRE`, 70s TTL) on money-moving POSTs. Known weakness: a burst across a window boundary can briefly double the limit; a sliding window or token bucket would fix it.
- Balance cache: reads only, short TTL (30s default), evicted via `TransactionSynchronizationManager.afterCommit()` only after a successful MySQL commit. **A transfer is never validated against the cache**, only against the locked row.
- Both fail open: if Redis is down the service keeps working (correctness lives in MySQL).

## 7. Reconciliation
A scheduled job (and an admin endpoint) proves: stored balance == ledger net for every account, every transaction has exactly 1 DEBIT and 1 CREDIT (`transactions LEFT JOIN ledger_entries` with `COUNT(e.id) = 2` and equal debit/credit sums), and total debits == total credits. It runs in a `REPEATABLE READ` read-only transaction so it sees one consistent snapshot while transfers keep committing under `READ COMMITTED`. `SUM(...)` aggregates return `DECIMAL(32,0)` in MySQL and are read via `BigDecimal.longValueExact()` to prevent silent overflow.
Limitation: with several app instances every instance would run it; a distributed lock (e.g. ShedLock) would fix that.

## 8. Async statements
`POST /accounts/{id}/statements` returns 202 immediately; a bounded thread pool (`ThreadPoolTaskExecutor`, core 2, max 4, queue 100) builds a CSV (max 10,000 rows, stored in `LONGTEXT`). The `statement_jobs` row (`BINARY(16)` UUID) is committed before the worker starts, so the worker can always find it.
Limitation: results live in the database; a real system would write files to object storage.

## 9. Security & UTC Normalization
Stateless JWT (HS256), BCrypt passwords, role claim (USER/ADMIN), ownership checks in the service layer, `/api/v1/admin/**` for ADMIN only. Secrets come from `.env`/environment, never from the repository.
Timestamps use `DATETIME(6)` with `--default-time-zone=+00:00`, `connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&preserveInstants=true`, `SET SESSION time_zone = '+00:00'`, and `hibernate.jdbc.time_zone=UTC`.

## 10. Not done (be honest about these)
No FX or multi-currency transfers; no refunds/reversals (would be new compensating transactions, never edits); no real payment gateway (deposit is a demo top-up); no refresh tokens; no outbox/event publishing; single-node only.

## Questions you should be able to answer
1. Why a double-entry ledger instead of just updating balances?
2. Why lock individually by primary key in ascending id order in MySQL InnoDB?
3. How do MySQL's `post_balanced_ledger_entries` + privilege separation replace PostgreSQL's `DEFERRABLE INITIALLY DEFERRED` constraint trigger, and what is the difference?
4. How does the `system_currency` generated column enforce partial uniqueness in MySQL?
5. Why is `transaction-isolation=TRANSACTION_READ_COMMITTED` configured on HikariCP instead of using MySQL's `REPEATABLE READ` default for transfers, and why does reconciliation use `REPEATABLE READ`?
6. Why does `--innodb-rollback-on-timeout=ON` matter in MySQL?
7. What happens if the client times out after the server committed? (Idempotency.)
8. Why is the Redis cache never used to approve a transfer, and why is eviction deferred to `afterCommit()`?
