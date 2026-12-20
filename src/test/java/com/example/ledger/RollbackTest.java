package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.common.ApiException;
import com.example.ledger.transfer.DepositRequest;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.Test;

class RollbackTest extends AbstractIntegrationTest {

    @Test
    void insufficientFundsLeavesNoTraceAndTheKeyCanBeRetried() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long from = newAccount(alice, 100);
        long to = newAccount(bob, 0);
        String key = "retry-" + UUID.randomUUID();
        long entriesBefore = countEntries(from) + countEntries(to);

        assertThatThrownBy(() -> payments.transfer(alice, key, new TransferRequest(from, to, 500, "INR")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("INSUFFICIENT_FUNDS"));

        assertThat(balanceOf(from)).isEqualTo(100);
        assertThat(balanceOf(to)).isEqualTo(0);
        assertThat(countEntries(from) + countEntries(to)).isEqualTo(entriesBefore);
        Long leftoverKeys = jdbc.queryForObject(
                "SELECT COUNT(*) FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?",
                Long.class, alice.userId(), key);
        assertThat(leftoverKeys).isEqualTo(0L); // the failed attempt released its claim

        // Top up, then retry with the SAME key: it now succeeds.
        payments.deposit(alice, from, UUID.randomUUID().toString(), new DepositRequest(1_000));
        payments.transfer(alice, key, new TransferRequest(from, to, 500, "INR"));
        assertThat(balanceOf(from)).isEqualTo(600);
        assertThat(balanceOf(to)).isEqualTo(500);
    }

    @Test
    void transferToAFrozenAccountWritesNothing() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long from = newAccount(alice, 1_000);
        long to = newAccount(bob, 0);
        jdbc.update("UPDATE accounts SET status = 'FROZEN' WHERE id = ?", to);
        long entriesBefore = countEntries(from) + countEntries(to);

        assertThatThrownBy(() -> payments.transfer(alice, UUID.randomUUID().toString(),
                new TransferRequest(from, to, 100, "INR")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("ACCOUNT_NOT_ACTIVE"));

        assertThat(balanceOf(from)).isEqualTo(1_000);
        assertThat(countEntries(from) + countEntries(to)).isEqualTo(entriesBefore);
    }

    @Test
    void cannotTransferFromSomeoneElsesAccount() {
        AuthUser alice = newUser();
        AuthUser mallory = newUser();
        long from = newAccount(alice, 1_000);
        long to = newAccount(mallory, 0);

        assertThatThrownBy(() -> payments.transfer(mallory, UUID.randomUUID().toString(),
                new TransferRequest(from, to, 100, "INR")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).getCode()).isEqualTo("NOT_ACCOUNT_OWNER"));
        assertThat(balanceOf(from)).isEqualTo(1_000);
    }
}
