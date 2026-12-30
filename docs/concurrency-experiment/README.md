# Locking experiment (Historical PostgreSQL SQL level, pgbench)

> **Historical PostgreSQL Reference:** This `pgbench` experiment was authored for the original PostgreSQL 16 schema and is preserved for historical reference only. It is **not** a MySQL benchmark and does not run against MySQL 8.4.

Shows why accounts are locked in ascending id order. It runs the same transfer logic as `TransferService`,
directly in PostgreSQL, from many parallel clients.

```bash
createdb ledger_exp
psql -d ledger_exp -f ../../src/main/resources/db/migration/V1__init.sql
psql -d ledger_exp -f setup.sql                      # 5 customer accounts with 10,000,000 each

# 1) Ordered locking (what the application does)
pgbench -n -c 16 -j 4 -t 300 -f ordered.pgb ledger_exp

# 2) Reconcile: expect 0 mismatches, debits = credits, total money unchanged
psql -d ledger_exp -f recon.sql

# 3) Control: lock "from" then "to" in request order (deadlock-prone). Use a time limit!
pgbench -n -c 16 -j 4 -T 20 -f unordered.pgb ledger_exp
psql -d ledger_exp -c "select deadlocks from pg_stat_database where datname='ledger_exp'"
```

Record YOUR numbers here after running it on your machine:

| Run | Clients | Transactions | Failed | Avg latency | TPS | Deadlocks |
|---|---|---|---|---|---|---|
| ordered | 16 | | | | | |
| unordered (control) | 16 | | | | | |

Note: with the unordered script every deadlock costs PostgreSQL's `deadlock_timeout` (1 s by default), so that run is slow by design.
