package com.example.ledger.recon;

import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Proves the books are consistent:
 *  1. every account's stored balance equals SUM(credits) - SUM(debits) of its ledger entries;
 *  2. every transaction's debits equal its credits;
 *  3. total debits equal total credits across the whole ledger.
 * Runs in a REPEATABLE READ read-only transaction so all queries see one consistent snapshot
 * even while transfers are committing.
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    private static final String MISMATCHED_ACCOUNTS =
            "SELECT a.id FROM accounts a "
                    + "LEFT JOIN (SELECT account_id, SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END) AS net "
                    + "           FROM ledger_entries GROUP BY account_id) e ON e.account_id = a.id "
                    + "WHERE a.balance <> COALESCE(e.net, 0) ORDER BY a.id";

    private static final String UNBALANCED_TRANSACTIONS =
            "SELECT transaction_id FROM ledger_entries GROUP BY transaction_id "
                    + "HAVING SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE -amount END) <> 0 "
                    + "ORDER BY transaction_id";

    private final JdbcTemplate jdbc;
    private volatile ReconciliationResult last;

    public ReconciliationService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    public ReconciliationResult run() {
        long accounts = scalar("SELECT COUNT(*) FROM accounts");
        List<Long> mismatched = jdbc.queryForList(MISMATCHED_ACCOUNTS, Long.class);
        List<Long> unbalanced = jdbc.queryForList(UNBALANCED_TRANSACTIONS, Long.class);
        long debits = scalar("SELECT COALESCE(SUM(amount), 0) FROM ledger_entries WHERE direction = 'DEBIT'");
        long credits = scalar("SELECT COALESCE(SUM(amount), 0) FROM ledger_entries WHERE direction = 'CREDIT'");

        boolean ok = mismatched.isEmpty() && unbalanced.isEmpty() && debits == credits;
        ReconciliationResult result =
                new ReconciliationResult(Instant.now(), accounts, mismatched, unbalanced, debits, credits, ok);
        this.last = result;
        if (ok) {
            log.info("Reconciliation OK: {} accounts, debits = credits = {}", accounts, debits);
        } else {
            log.error("RECONCILIATION FAILED: mismatchedAccounts={} unbalancedTransactions={} debits={} credits={}",
                    mismatched, unbalanced, debits, credits);
        }
        return result;
    }

    public ReconciliationResult lastResult() {
        return last;
    }

    private long scalar(String sql) {
        Long value = jdbc.queryForObject(sql, Long.class);
        return value == null ? 0L : value;
    }
}
