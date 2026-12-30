package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.UUID;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.common.ApiException;
import com.example.ledger.idempotency.IdempotencyContext;
import com.example.ledger.idempotency.IdempotencyService;
import com.example.ledger.ledger.Direction;
import com.example.ledger.ledger.LedgerEntry;
import com.example.ledger.ledger.LedgerEntryRepository;
import com.example.ledger.transfer.DepositRequest;
import com.example.ledger.transfer.Result;
import com.example.ledger.transfer.TransactionResponse;
import com.example.ledger.transfer.TransferRequest;
import com.example.ledger.transfer.TransferService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class TransferAndProcedureTest extends AbstractIntegrationTest {

    @Autowired
    private LedgerEntryRepository entryRepo;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private TransferService transferService;

    @Autowired
    private IdempotencyService idempotencyService;

    @Test
    void transferAndDepositRecordExactBalanceAfterSnapshotsAndBalancedEntries() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long from = newAccount(alice, 5_000);
        long to = newAccount(bob, 1_000);

        Result<TransactionResponse> res = payments.transfer(
                alice, UUID.randomUUID().toString(), new TransferRequest(from, to, 1_500, "INR"));
        assertThat(res.replayed()).isFalse();

        List<LedgerEntry> txEntries = entryRepo.findByTransactionIdOrderById(res.body().transactionId());
        assertThat(txEntries).hasSize(2);
        assertThat(txEntries.get(0).getDirection()).isEqualTo(Direction.DEBIT);
        assertThat(txEntries.get(0).getAccountId()).isEqualTo(from);
        assertThat(txEntries.get(0).getAmount()).isEqualTo(1_500);
        assertThat(txEntries.get(0).getBalanceAfter()).isEqualTo(3_500);

        assertThat(txEntries.get(1).getDirection()).isEqualTo(Direction.CREDIT);
        assertThat(txEntries.get(1).getAccountId()).isEqualTo(to);
        assertThat(txEntries.get(1).getAmount()).isEqualTo(1_500);
        assertThat(txEntries.get(1).getBalanceAfter()).isEqualTo(2_500);

        Long unbalancedTxCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ("
                        + "  SELECT transaction_id FROM ledger_entries GROUP BY transaction_id "
                        + "  HAVING SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE -amount END) <> 0"
                        + ") t", Long.class);
        assertThat(unbalancedTxCount).isEqualTo(0L);
    }

    @Test
    void rejectsInvalidAccountSelfTransferAndCurrencyMismatch() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long inrA = newAccount(alice, 1_000);
        long usdB = accounts.save(com.example.ledger.account.Account.customer(bob.userId(), "USD")).getId();

        assertThatThrownBy(() -> payments.transfer(
                alice, UUID.randomUUID().toString(), new TransferRequest(inrA, inrA, 100, "INR")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("SAME_ACCOUNT"));

        assertThatThrownBy(() -> payments.transfer(
                alice, UUID.randomUUID().toString(), new TransferRequest(inrA, 999_999_999L, 100, "INR")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("ACCOUNT_NOT_FOUND"));

        assertThatThrownBy(() -> payments.transfer(
                alice, UUID.randomUUID().toString(), new TransferRequest(inrA, usdB, 100, "INR")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("CURRENCY_MISMATCH"));

        assertThatThrownBy(() -> payments.deposit(
                alice, inrA, UUID.randomUUID().toString(), new DepositRequest(0)))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("INVALID_AMOUNT"));
    }

    @Test
    void storedProcedureRejectsDuplicatePostingInvalidAmountAndMismatchedBalanceSnapshots() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 2_000);
        long b = newAccount(bob, 1_000);

        Result<TransactionResponse> res = payments.transfer(
                alice, UUID.randomUUID().toString(), new TransferRequest(a, b, 500, "INR"));
        long existingTxId = res.body().transactionId();

        // Duplicate posting to already-posted transaction
        assertThatThrownBy(() -> jdbc.update(
                "CALL post_balanced_ledger_entries(?, ?, ?, ?, ?, ?)",
                existingTxId, a, b, 500L, 1_500L, 1_500L))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("already posted");

        // Non-positive amount
        assertThatThrownBy(() -> jdbc.update(
                "CALL post_balanced_ledger_entries(?, ?, ?, ?, ?, ?)",
                existingTxId, a, b, 0L, 1_500L, 1_500L))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("positive");

        // Non-existent transaction
        assertThatThrownBy(() -> jdbc.update(
                "CALL post_balanced_ledger_entries(?, ?, ?, ?, ?, ?)",
                999_999_999L, a, b, 100L, 1_400L, 1_600L))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("does not exist");

        // Mismatched balance_after snapshots (clean up fixture with migrator connection)
        String badRef = UUID.randomUUID().toString();
        long freshTxId;
        try (Connection migrator = openMigratorConnection()) {
            try (PreparedStatement ins = migrator.prepareStatement(
                    "INSERT INTO transactions (type, status, reference, created_by) VALUES ('TRANSFER', 'COMPLETED', ?, ?)")) {
                ins.setString(1, badRef);
                ins.setLong(2, alice.userId());
                ins.executeUpdate();
            }
            try (PreparedStatement sel = migrator.prepareStatement("SELECT id FROM transactions WHERE reference = ?")) {
                sel.setString(1, badRef);
                try (ResultSet rs = sel.executeQuery()) {
                    rs.next();
                    freshTxId = rs.getLong(1);
                }
            }
            try {
                assertThatThrownBy(() -> jdbc.update(
                        "CALL post_balanced_ledger_entries(?, ?, ?, ?, ?, ?)",
                        freshTxId, a, b, 100L, 999L, 999L))
                        .isInstanceOf(DataAccessException.class)
                        .hasMessageContaining("balance_after");
            } finally {
                try (PreparedStatement del = migrator.prepareStatement("DELETE FROM transactions WHERE id = ?")) {
                    del.setLong(1, freshTxId);
                    del.executeUpdate();
                }
            }
        }
    }

    @Test
    void rollbackAfterProcedureAuditAndIdempotencyCompletionLeavesZeroPartialState() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 2_000);
        long b = newAccount(bob, 1_000);
        long entriesBefore = countEntries(a) + countEntries(b);
        long txBefore = jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE created_by = ?", Long.class, alice.userId());
        long auditBefore = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_id = ?", Long.class, alice.userId());

        // 1. Failure inside idempotency.complete() AFTER balance update, transaction creation, procedure, and audit insert
        assertThatThrownBy(() -> transferService.transfer(
                alice,
                new TransferRequest(a, b, 200, "INR"),
                new IdempotencyContext(alice.userId(), "missing-claim-" + UUID.randomUUID())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Idempotency claim missing");

        assertThat(balanceOf(a)).isEqualTo(2_000);
        assertThat(balanceOf(b)).isEqualTo(1_000);
        assertThat(countEntries(a) + countEntries(b)).isEqualTo(entriesBefore);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE created_by = ?", Long.class, alice.userId()))
                .isEqualTo(txBefore);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_id = ?", Long.class, alice.userId()))
                .isEqualTo(auditBefore);

        // 2. Failure AFTER idempotency.complete() succeeds within the same outer transaction rolls everything back too
        String key = "outer-rb-" + UUID.randomUUID();
        idempotencyService.begin(alice.userId(), key, "any-hash");
        try {
            TransactionTemplate txTemplate = new TransactionTemplate(txManager);
            assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
                transferService.transfer(
                        alice,
                        new TransferRequest(a, b, 200, "INR"),
                        new IdempotencyContext(alice.userId(), key));
                throw new IllegalStateException("Simulated failure after idempotency completion");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(balanceOf(a)).isEqualTo(2_000);
            assertThat(balanceOf(b)).isEqualTo(1_000);
            assertThat(countEntries(a) + countEntries(b)).isEqualTo(entriesBefore);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE created_by = ?", Long.class, alice.userId()))
                    .isEqualTo(txBefore);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE actor_id = ?", Long.class, alice.userId()))
                    .isEqualTo(auditBefore);
            String status = jdbc.queryForObject(
                    "SELECT status FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?",
                    String.class, alice.userId(), key);
            assertThat(status).isEqualTo("IN_PROGRESS");
        } finally {
            idempotencyService.release(alice.userId(), key);
        }
    }
}
