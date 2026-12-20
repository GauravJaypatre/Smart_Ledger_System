INSERT INTO users(email,password_hash,role) SELECT 'u'||g||'@x.com','h','USER' FROM generate_series(1,5) g;
INSERT INTO accounts(user_id,currency,type) SELECT g,'INR','CUSTOMER' FROM generate_series(1,5) g;   -- ids 4..8 (1..3 are system)
BEGIN;
INSERT INTO transactions(type,status,reference) SELECT 'DEPOSIT','COMPLETED','seed'||g FROM generate_series(1,5) g;
-- one deposit tx per customer account: DEBIT system INR (id 1), CREDIT customer
INSERT INTO ledger_entries(transaction_id,account_id,direction,amount,balance_after)
  SELECT g,1,'DEBIT',10000000,-10000000*g FROM generate_series(1,5) g;
INSERT INTO ledger_entries(transaction_id,account_id,direction,amount,balance_after)
  SELECT g,3+g,'CREDIT',10000000,10000000 FROM generate_series(1,5) g;
UPDATE accounts SET balance = 10000000 WHERE id BETWEEN 4 AND 8;
UPDATE accounts SET balance = -50000000 WHERE id = 1;
COMMIT;
