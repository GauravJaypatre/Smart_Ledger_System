-- Payments & Ledger Service: initial MySQL 8.4 (InnoDB) schema.
-- Money is stored as BIGINT minor units (paise/cents). Never floating point.
-- Account balance convention: balance = SUM(credits) - SUM(debits).
-- Double-entry guarantee: MySQL lacks PostgreSQL DEFERRABLE INITIALLY DEFERRED constraint triggers,
-- so balanced DEBIT+CREDIT posting is enforced atomically by the post_balanced_ledger_entries
-- stored procedure (SQL SECURITY DEFINER), paired with a unique (transaction_id, direction) index
-- and restricted runtime privileges (ledger_app has SELECT-only on ledger_entries).

CREATE TABLE users (
    id            BIGINT AUTO_INCREMENT PRIMARY KEY,
    email         VARCHAR(255) NOT NULL,
    password_hash VARCHAR(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    role          VARCHAR(16)  NOT NULL,
    created_at    DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_users_email UNIQUE (email),
    CONSTRAINT chk_users_role CHECK (role IN ('USER', 'ADMIN'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE accounts (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id         BIGINT NULL,
    currency        VARCHAR(3)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    type            VARCHAR(16) NOT NULL,
    status          VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    balance         BIGINT      NOT NULL DEFAULT 0,
    version         BIGINT      NOT NULL DEFAULT 0,
    created_at      DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    system_currency VARCHAR(3)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin GENERATED ALWAYS AS (
        CASE
            WHEN type = 'SYSTEM' THEN currency
            ELSE NULL
        END
    ) STORED,
    CONSTRAINT fk_accounts_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT chk_accounts_type CHECK (type IN ('CUSTOMER', 'SYSTEM')),
    CONSTRAINT chk_accounts_status CHECK (status IN ('ACTIVE', 'FROZEN', 'CLOSED')),
    CONSTRAINT chk_balance_non_negative CHECK (type = 'SYSTEM' OR balance >= 0),
    CONSTRAINT chk_owner CHECK (
        (type = 'CUSTOMER' AND user_id IS NOT NULL)
        OR (type = 'SYSTEM' AND user_id IS NULL)
    ),
    INDEX idx_accounts_user (user_id),
    -- Exactly one system (cash) account per currency (MySQL equivalent of partial unique index)
    UNIQUE INDEX uq_system_account_currency (system_currency)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE transactions (
    id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    type       VARCHAR(16) NOT NULL,
    status     VARCHAR(16) NOT NULL,
    reference  VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    created_by BIGINT      NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT uq_transactions_reference UNIQUE (reference),
    CONSTRAINT fk_transactions_user FOREIGN KEY (created_by) REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT chk_transactions_type CHECK (type IN ('TRANSFER', 'DEPOSIT')),
    CONSTRAINT chk_transactions_status CHECK (status IN ('COMPLETED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE ledger_entries (
    id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    transaction_id BIGINT      NOT NULL,
    account_id     BIGINT      NOT NULL,
    direction      VARCHAR(8)  NOT NULL,
    amount         BIGINT      NOT NULL,
    balance_after  BIGINT      NOT NULL,
    created_at     DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_entries_transaction FOREIGN KEY (transaction_id) REFERENCES transactions (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_entries_account FOREIGN KEY (account_id) REFERENCES accounts (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT chk_entries_direction CHECK (direction IN ('DEBIT', 'CREDIT')),
    CONSTRAINT chk_entries_amount CHECK (amount > 0),
    UNIQUE INDEX uq_ledger_tx_direction (transaction_id, direction),
    INDEX idx_entries_account (account_id, id),
    INDEX idx_entries_transaction (transaction_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- Ledger entries are append-only: no UPDATE, no DELETE, enforced by the database itself.
DELIMITER $$

CREATE TRIGGER trg_ledger_entries_no_update
    BEFORE UPDATE ON ledger_entries
    FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000'
        SET MESSAGE_TEXT = 'ledger_entries is append-only (UPDATE not allowed)';
END$$

CREATE TRIGGER trg_ledger_entries_no_delete
    BEFORE DELETE ON ledger_entries
    FOR EACH ROW
BEGIN
    SIGNAL SQLSTATE '45000'
        SET MESSAGE_TEXT = 'ledger_entries is append-only (DELETE not allowed)';
END$$

-- Atomic double-entry posting procedure participating in the caller's transaction.
-- Does NOT issue START TRANSACTION, COMMIT, or ROLLBACK.
CREATE PROCEDURE post_balanced_ledger_entries(
    IN p_transaction_id BIGINT,
    IN p_debit_account_id BIGINT,
    IN p_credit_account_id BIGINT,
    IN p_amount BIGINT,
    IN p_debit_balance_after BIGINT,
    IN p_credit_balance_after BIGINT
)
SQL SECURITY DEFINER
BEGIN
    DECLARE v_tx_type VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_tx_status VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_existing_count BIGINT DEFAULT 0;

    DECLARE v_first_id BIGINT;
    DECLARE v_second_id BIGINT;
    DECLARE v_first_currency VARCHAR(3) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
    DECLARE v_second_currency VARCHAR(3) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
    DECLARE v_first_type VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_second_type VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_first_status VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_second_status VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_first_balance BIGINT;
    DECLARE v_second_balance BIGINT;

    DECLARE v_debit_currency VARCHAR(3) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
    DECLARE v_credit_currency VARCHAR(3) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin;
    DECLARE v_debit_type VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_credit_type VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_debit_status VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_credit_status VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
    DECLARE v_debit_balance BIGINT;
    DECLARE v_credit_balance BIGINT;

    DECLARE v_not_found BOOLEAN DEFAULT FALSE;
    DECLARE CONTINUE HANDLER FOR NOT FOUND SET v_not_found = TRUE;

    IF p_amount IS NULL OR p_amount <= 0 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Posting amount must be positive';
    END IF;

    IF p_transaction_id IS NULL OR p_debit_account_id IS NULL OR p_credit_account_id IS NULL THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Transaction and account ids must not be null';
    END IF;

    IF p_debit_account_id = p_credit_account_id THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Debit and credit accounts must differ';
    END IF;

    IF p_debit_balance_after IS NULL OR p_credit_balance_after IS NULL THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'balance_after snapshots must not be null';
    END IF;

    SET v_not_found = FALSE;
    SELECT type, status
      INTO v_tx_type, v_tx_status
      FROM transactions
     WHERE id = p_transaction_id
     FOR UPDATE;

    IF v_not_found THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Transaction does not exist';
    END IF;

    IF v_tx_status <> 'COMPLETED' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Transaction status is invalid for posting';
    END IF;

    SELECT COUNT(*)
      INTO v_existing_count
      FROM ledger_entries
     WHERE transaction_id = p_transaction_id;

    IF v_existing_count > 0 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Ledger entries already posted for this transaction';
    END IF;

    -- Lock both accounts individually in ascending primary-key order.
    SET v_first_id = LEAST(p_debit_account_id, p_credit_account_id);
    SET v_second_id = GREATEST(p_debit_account_id, p_credit_account_id);

    SET v_not_found = FALSE;
    SELECT currency, type, status, balance
      INTO v_first_currency, v_first_type, v_first_status, v_first_balance
      FROM accounts
     WHERE id = v_first_id
     FOR UPDATE;

    IF v_not_found THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'One of the accounts does not exist';
    END IF;

    SET v_not_found = FALSE;
    SELECT currency, type, status, balance
      INTO v_second_currency, v_second_type, v_second_status, v_second_balance
      FROM accounts
     WHERE id = v_second_id
     FOR UPDATE;

    IF v_not_found THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'One of the accounts does not exist';
    END IF;

    IF p_debit_account_id = v_first_id THEN
        SET v_debit_currency = v_first_currency;
        SET v_debit_type = v_first_type;
        SET v_debit_status = v_first_status;
        SET v_debit_balance = v_first_balance;
        SET v_credit_currency = v_second_currency;
        SET v_credit_type = v_second_type;
        SET v_credit_status = v_second_status;
        SET v_credit_balance = v_second_balance;
    ELSE
        SET v_debit_currency = v_second_currency;
        SET v_debit_type = v_second_type;
        SET v_debit_status = v_second_status;
        SET v_debit_balance = v_second_balance;
        SET v_credit_currency = v_first_currency;
        SET v_credit_type = v_first_type;
        SET v_credit_status = v_first_status;
        SET v_credit_balance = v_first_balance;
    END IF;

    IF v_debit_currency <> v_credit_currency THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Currency mismatch between debit and credit accounts';
    END IF;

    IF v_credit_type <> 'CUSTOMER' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Credit account must be a CUSTOMER account';
    END IF;

    IF v_tx_type = 'TRANSFER' AND v_debit_type <> 'CUSTOMER' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Transfer debit account must be a CUSTOMER account';
    END IF;

    IF v_tx_type = 'DEPOSIT' AND v_debit_type <> 'SYSTEM' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Deposit debit account must be a SYSTEM account';
    END IF;

    IF v_debit_status <> 'ACTIVE' OR v_credit_status <> 'ACTIVE' THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Both accounts must be ACTIVE';
    END IF;

    IF v_debit_type = 'CUSTOMER' AND p_debit_balance_after < 0 THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Customer balance cannot become negative';
    END IF;

    IF v_debit_balance <> p_debit_balance_after OR v_credit_balance <> p_credit_balance_after THEN
        SIGNAL SQLSTATE '45000'
            SET MESSAGE_TEXT = 'Account balances do not match balance_after snapshots';
    END IF;

    -- Insert both DEBIT and CREDIT atomically in one statement from the same validated amount.
    INSERT INTO ledger_entries (transaction_id, account_id, direction, amount, balance_after, created_at)
    VALUES
        (p_transaction_id, p_debit_account_id,  'DEBIT',  p_amount, p_debit_balance_after,  UTC_TIMESTAMP(6)),
        (p_transaction_id, p_credit_account_id, 'CREDIT', p_amount, p_credit_balance_after, UTC_TIMESTAMP(6));
END$$

DELIMITER ;

CREATE TABLE idempotency_keys (
    id              BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id         BIGINT       NOT NULL,
    idempotency_key VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    request_hash    VARCHAR(64)  CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    status          VARCHAR(16)  NOT NULL,
    response_body   MEDIUMTEXT   NULL,
    created_at      DATETIME(6)  NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    completed_at    DATETIME(6)  NULL,
    CONSTRAINT fk_idempotency_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT uq_idempotency UNIQUE (user_id, idempotency_key),
    CONSTRAINT chk_idempotency_status CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    INDEX idx_idempotency_cleanup (status, completed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE audit_log (
    id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    actor_id   BIGINT      NULL,
    action     VARCHAR(64) NOT NULL,
    entity     VARCHAR(64) NOT NULL,
    entity_id  BIGINT      NULL,
    details    TEXT        NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    INDEX idx_audit_entity (entity, entity_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE statement_jobs (
    id           BINARY(16)  PRIMARY KEY,
    account_id   BIGINT      NOT NULL,
    requested_by BIGINT      NOT NULL,
    status       VARCHAR(16) NOT NULL,
    content      LONGTEXT    NULL,
    error        TEXT        NULL,
    created_at   DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    completed_at DATETIME(6) NULL,
    CONSTRAINT fk_statement_account FOREIGN KEY (account_id) REFERENCES accounts (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT fk_statement_user FOREIGN KEY (requested_by) REFERENCES users (id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT chk_statement_status CHECK (status IN ('PENDING', 'RUNNING', 'DONE', 'FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

-- One system (cash) account per supported currency. Deposits are DEBIT system / CREDIT customer.
INSERT INTO accounts (user_id, currency, type, status) VALUES
    (NULL, 'INR', 'SYSTEM', 'ACTIVE'),
    (NULL, 'USD', 'SYSTEM', 'ACTIVE'),
    (NULL, 'EUR', 'SYSTEM', 'ACTIVE');

-- Principle of least privilege: runtime user gets only the minimum operations each table requires.
-- Historical audit_log, transactions, and users are read+append only; accounts/statement_jobs cannot be deleted;
-- ledger_entries is SELECT-only (writes must go through post_balanced_ledger_entries).
GRANT SELECT, INSERT                 ON users            TO 'ledger_app'@'%';
GRANT SELECT, INSERT, UPDATE         ON accounts         TO 'ledger_app'@'%';
GRANT SELECT, INSERT                 ON transactions     TO 'ledger_app'@'%';
GRANT SELECT, INSERT, UPDATE, DELETE ON idempotency_keys TO 'ledger_app'@'%';
GRANT SELECT, INSERT                 ON audit_log        TO 'ledger_app'@'%';
GRANT SELECT, INSERT, UPDATE         ON statement_jobs   TO 'ledger_app'@'%';
GRANT SELECT                         ON ledger_entries   TO 'ledger_app'@'%';
GRANT EXECUTE ON PROCEDURE post_balanced_ledger_entries  TO 'ledger_app'@'%';
