\echo 'accounts whose balance != ledger net (expect 0 rows):'
SELECT a.id FROM accounts a
LEFT JOIN (SELECT account_id, SUM(CASE WHEN direction='CREDIT' THEN amount ELSE -amount END) AS net FROM ledger_entries GROUP BY account_id) e ON e.account_id=a.id
WHERE a.balance <> COALESCE(e.net,0) ORDER BY a.id;
\echo 'unbalanced transactions (expect 0 rows):'
SELECT transaction_id FROM ledger_entries GROUP BY transaction_id HAVING SUM(CASE WHEN direction='DEBIT' THEN amount ELSE -amount END) <> 0;
\echo 'totals (debits must equal credits):'
SELECT SUM(amount) FILTER (WHERE direction='DEBIT') AS debits, SUM(amount) FILTER (WHERE direction='CREDIT') AS credits FROM ledger_entries;
\echo 'sum of 5 customer balances (expect 50000000):'
SELECT SUM(balance) FROM accounts WHERE id BETWEEN 4 AND 8;
\echo 'transfers recorded (expect 4800) and min customer balance (>=0):'
SELECT (SELECT count(*) FROM transactions WHERE type='TRANSFER') AS transfers, (SELECT min(balance) FROM accounts WHERE id BETWEEN 4 AND 8) AS min_balance;
