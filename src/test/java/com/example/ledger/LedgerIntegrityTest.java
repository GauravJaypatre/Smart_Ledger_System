package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.recon.ReconciliationResult;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class LedgerIntegrityTest extends AbstractIntegrationTest {

    @Test
    void ledgerEntriesCannotBeUpdatedOrDeleted() {
        AuthUser alice = newUser();
        long account = newAccount(alice, 1_000);
        Long entryId = jdbc.queryForObject(
                "SELECT id FROM ledger_entries WHERE account_id = ? ORDER BY id LIMIT 1", Long.class, account);

        assertThatThrownBy(() -> jdbc.update("UPDATE ledger_entries SET amount = 1 WHERE id = ?", entryId))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM ledger_entries WHERE id = ?", entryId))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
    }

    @Test
    void reconciliationPassesAfterNormalActivity() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 5_000);
        long b = newAccount(bob, 5_000);
        payments.transfer(alice, UUID.randomUUID().toString(), new TransferRequest(a, b, 1_250, "INR"));
        payments.transfer(bob, UUID.randomUUID().toString(), new TransferRequest(b, a, 300, "INR"));

        ReconciliationResult result = reconciliation.run();
        assertThat(result.ok()).isTrue();
        assertThat(result.totalDebits()).isEqualTo(result.totalCredits());
    }

    @Test
    void reconciliationDetectsATamperedBalance() {
        AuthUser alice = newUser();
        long account = newAccount(alice, 2_000);
        try {
            // Simulate corruption: a balance changed outside the ledger.
            jdbc.update("UPDATE accounts SET balance = balance + 1 WHERE id = ?", account);

            ReconciliationResult result = reconciliation.run();
            assertThat(result.ok()).isFalse();
            assertThat(result.mismatchedAccountIds()).contains(account);
        } finally {
            jdbc.update("UPDATE accounts SET balance = balance - 1 WHERE id = ?", account);
        }
        assertThat(reconciliation.run().ok()).isTrue();
    }
}
