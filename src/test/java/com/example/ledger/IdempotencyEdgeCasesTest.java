package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.idempotency.IdempotencyService;
import com.example.ledger.transfer.Result;
import com.example.ledger.transfer.TransactionResponse;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class IdempotencyEdgeCasesTest extends AbstractIntegrationTest {

    @Autowired
    private IdempotencyService idempotencyService;

    @Test
    void idempotencyKeysAreCaseSensitiveTrailingSpaceSensitiveAndScopedPerUser() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long aliceAcc = newAccount(alice, 5_000);
        long bobAcc = newAccount(bob, 5_000);

        String baseKey = "CaseKey-" + UUID.randomUUID();
        String lowerKey = baseKey.toLowerCase();
        String trailingSpaceKey = baseKey + " ";

        Result<TransactionResponse> r1 = payments.transfer(alice, baseKey, new TransferRequest(aliceAcc, bobAcc, 100, "INR"));
        Result<TransactionResponse> r2 = payments.transfer(alice, lowerKey, new TransferRequest(aliceAcc, bobAcc, 100, "INR"));
        Result<TransactionResponse> r3 = payments.transfer(alice, trailingSpaceKey, new TransferRequest(aliceAcc, bobAcc, 100, "INR"));
        Result<TransactionResponse> r4 = payments.transfer(bob, baseKey, new TransferRequest(bobAcc, aliceAcc, 50, "INR"));

        assertThat(r1.replayed()).isFalse();
        assertThat(r2.replayed()).isFalse();
        assertThat(r3.replayed()).isFalse();
        assertThat(r4.replayed()).isFalse();
        assertThat(r1.body().transactionId())
                .isNotEqualTo(r2.body().transactionId())
                .isNotEqualTo(r3.body().transactionId());
        assertThat(balanceOf(aliceAcc)).isEqualTo(4_750);
        assertThat(balanceOf(bobAcc)).isEqualTo(5_250);

        // Retry after committed response (simulating lost HTTP response) replays without moving money again
        Result<TransactionResponse> replay = payments.transfer(alice, trailingSpaceKey, new TransferRequest(aliceAcc, bobAcc, 100, "INR"));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.body().transactionId()).isEqualTo(r3.body().transactionId());
        assertThat(balanceOf(aliceAcc)).isEqualTo(4_750);
    }

    @Test
    void expiredInProgressClaimsAndOldCompletedKeysAreCleanedUpWithoutDisruptingActiveRequests() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long from = newAccount(alice, 5_000);
        long to = newAccount(bob, 0);

        String abandonedKey = "abandoned-" + UUID.randomUUID();
        String oldCompletedKey = "old-completed-" + UUID.randomUUID();
        String activeInProgressKey = "active-" + UUID.randomUUID();

        Timestamp twoHoursAgo = Timestamp.from(Instant.now().minusSeconds(7200));
        Timestamp twoDaysAgo = Timestamp.from(Instant.now().minusSeconds(48 * 3600));

        jdbc.update("INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, status, created_at) "
                        + "VALUES (?, ?, 'hash-1', 'IN_PROGRESS', ?)",
                alice.userId(), abandonedKey, twoHoursAgo);

        IdempotencyService.Outcome reclaimed = idempotencyService.begin(alice.userId(), abandonedKey, "hash-2");
        assertThat(reclaimed.state()).isEqualTo(IdempotencyService.State.CLAIMED);
        idempotencyService.release(alice.userId(), abandonedKey);

        jdbc.update("INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, status, response_body, created_at, completed_at) "
                        + "VALUES (?, ?, 'hash-old', 'COMPLETED', '{}', ?, ?)",
                alice.userId(), oldCompletedKey, twoDaysAgo, twoDaysAgo);

        // Race purgeOldKeys() concurrently with active IN_PROGRESS claim and live transfers
        IdempotencyService.Outcome activeClaim = idempotencyService.begin(alice.userId(), activeInProgressKey, "active-hash");
        assertThat(activeClaim.state()).isEqualTo(IdempotencyService.State.CLAIMED);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch gate = new CountDownLatch(1);
        Future<?> purgeFuture = pool.submit(() -> {
            gate.await();
            idempotencyService.purgeOldKeys();
            return null;
        });
        Future<?> transferFuture = pool.submit(() -> {
            gate.await();
            payments.transfer(alice, "live-" + UUID.randomUUID(), new TransferRequest(from, to, 500, "INR"));
            return null;
        });
        gate.countDown();
        purgeFuture.get(15, TimeUnit.SECONDS);
        transferFuture.get(15, TimeUnit.SECONDS);
        pool.shutdown();

        Long oldRemaining = jdbc.queryForObject(
                "SELECT COUNT(*) FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?",
                Long.class, alice.userId(), oldCompletedKey);
        assertThat(oldRemaining).isEqualTo(0L);

        Long activeRemaining = jdbc.queryForObject(
                "SELECT COUNT(*) FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ? AND status = 'IN_PROGRESS'",
                Long.class, alice.userId(), activeInProgressKey);
        assertThat(activeRemaining).isEqualTo(1L);
        idempotencyService.release(alice.userId(), activeInProgressKey);
        assertThat(balanceOf(from)).isEqualTo(4_500);
        assertThat(balanceOf(to)).isEqualTo(500);
    }
}
