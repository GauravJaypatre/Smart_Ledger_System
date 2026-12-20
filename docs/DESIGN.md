# Design decisions and trade-offs

Each section: what was decided, why, and what it costs. Be ready to explain every one of these.

## 1. Double-entry ledger
Every money movement is a `transactions` row plus two or more immutable `ledger_entries` (DEBIT and CREDIT) that sum to zero.
Convention: `balance = SUM(credits) - SUM(debits)`. A deposit is DEBIT system cash / CREDIT customer; a transfer is DEBIT sender / CREDIT receiver.
- Why: the entries are an audit trail and let us *prove* balances (reconciliation). A bare `balance` column cannot explain itself.
- Cost: more rows and joins; the `accounts.balance` column is a deliberate denormalisation that must be kept in sync (reconciliation checks it).

## 2. Money is BIGINT minor units
`10050` means INR 100.50. No floating point, no rounding surprises. Currency is a 3-letter code; cross-currency transfers are rejected (no FX in this version).

## 3. Concurrency: pessimistic row locks in a fixed order
A transfer locks both account rows (`PESSIMISTIC_WRITE`, i.e. `SELECT ... FOR UPDATE`) **in ascending id order**, validates, writes entries, updates balances, commits.
- Why pessimistic: contention on a hot account is expected; retrying optimistic failures would waste work and is awkward for money.
- Why ordered: A->B and B->A would otherwise each hold one lock and wait for the other (deadlock). See `docs/concurrency-experiment`.
- `@Version` on `Account` is a second line of defence for any path that forgets to take the lock.
- Trap avoided: accounts are never loaded before the lock query in the same transaction (a managed entity would keep a stale balance after the lock is granted). Deposits use scalar lookups for that reason.
- Cost: the single system cash account per currency is a hot row, so deposits serialise on it. Fix at scale: several system accounts per currency, or batch deposits.

## 4. Invariants enforced by the database, not just by Java
- `CHECK (balance >= 0)` for customer accounts; `CHECK (amount > 0)`; one system account per currency (partial unique index).
- `ledger_entries` is append-only: a trigger rejects UPDATE and DELETE.
- A deferred constraint trigger checks at COMMIT that each transaction's debits equal credits.
If application code has a bug, the database refuses to store an inconsistent ledger.

## 5. Idempotency (safe retries)
Client sends `Idempotency-Key`. `begin()` claims it with `INSERT ... ON CONFLICT DO NOTHING` (atomic, no race).
- Same key, same request, finished: the stored response is replayed (HTTP 200, `Idempotent-Replayed: true`), no new money movement.
- Same key, still running: 409. Same key, different request: 422.
- The key is marked COMPLETED *inside* the business transaction, so "done" and "money moved" commit atomically.
- On failure the claim is released so the client can retry the same key. A claim abandoned by a crashed process expires (default 5 min).
- Cost: stored responses and a periodic purge of old keys.

## 6. Redis: used where it is safe
- Rate limit: fixed-window counter per user (INCR + EXPIRE) on money-moving POSTs. Known weakness: a burst across a window boundary can briefly double the limit; a sliding window or token bucket would fix it.
- Balance cache: reads only, short TTL, evicted after commit. **A transfer is never validated against the cache**, only against the locked row.
- Both fail open: if Redis is down the service keeps working (correctness lives in PostgreSQL).

## 7. Reconciliation
A scheduled job (and an admin endpoint) proves: stored balance == ledger net for every account, every transaction balanced, total debits == total credits. It runs in a REPEATABLE READ read-only transaction so it sees one consistent snapshot while transfers keep committing.
Limitation: with several app instances every instance would run it; a distributed lock (e.g. ShedLock) would fix that.

## 8. Async statements
`POST /accounts/{id}/statements` returns 202 immediately; a bounded thread pool (`ThreadPoolTaskExecutor`, queue 100) builds a CSV (max 10,000 rows). The job row is committed before the worker starts, so the worker can always find it.
Limitation: results live in the database; a real system would write files to object storage.

## 9. Security
Stateless JWT (HS256), BCrypt passwords, role claim (USER/ADMIN), ownership checks in the service layer, `/api/v1/admin/**` for ADMIN only. The secret comes from the environment, never from the repository.

## 10. Not done (be honest about these)
No FX or multi-currency transfers; no refunds/reversals (would be new compensating transactions, never edits); no real payment gateway (deposit is a demo top-up); no refresh tokens; no outbox/event publishing; single-node only.

## Questions you should be able to answer
1. Why a double-entry ledger instead of just updating balances?
2. Why lock in id order? Show the deadlock without it.
3. Pessimistic vs optimistic locking here: which and why? What is `@Version` for then?
4. What happens if the client times out after the server committed? (Idempotency.)
5. Why is the claim in its own statement and the completion inside the business transaction?
6. Why is the Redis cache never used to approve a transfer?
7. Which isolation level does a transfer run at (READ COMMITTED) and why is that enough with row locks? Why does reconciliation use REPEATABLE READ?
8. What are the trade-offs of the denormalised `balance` column?
9. What breaks if two app instances run? (Reconciliation duplicates, fixed-window limits are shared via Redis so those are fine.)
10. How would you scale the hot system account?
