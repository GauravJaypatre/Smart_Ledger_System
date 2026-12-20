package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.common.ApiException;
import com.example.ledger.transfer.Result;
import com.example.ledger.transfer.TransactionResponse;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class IdempotencyTest extends AbstractIntegrationTest {

    @Test
    void twentyParallelRequestsWithTheSameKeyCreateExactlyOneTransfer() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long from = newAccount(alice, 10_000);
        long to = newAccount(bob, 0);
        String key = "same-key-" + UUID.randomUUID();
        TransferRequest request = new TransferRequest(from, to, 1_000, "INR");

        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        Set<Long> successIds = Collections.synchronizedSet(new HashSet<>());
        Set<String> errorCodes = Collections.synchronizedSet(new HashSet<>());
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                startGate.await();
                try {
                    Result<TransactionResponse> r = payments.transfer(alice, key, request);
                    successIds.add(r.body().transactionId());
                } catch (ApiException e) {
                    errorCodes.add(e.getCode());
                }
                return null;
            }));
        }
        startGate.countDown();
        for (Future<Object> f : futures) {
            f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();

        // Exactly one real transfer, and every successful caller saw the same transaction id.
        assertThat(successIds).hasSize(1);
        assertThat(errorCodes).isSubsetOf("REQUEST_IN_PROGRESS");
        Long transferCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions WHERE type = 'TRANSFER' AND created_by = ?", Long.class, alice.userId());
        assertThat(transferCount).isEqualTo(1L);
        assertThat(balanceOf(from)).isEqualTo(9_000);
        assertThat(balanceOf(to)).isEqualTo(1_000);

        // A later retry is answered from the stored response, with no new money movement.
        Result<TransactionResponse> replay = payments.transfer(alice, key, request);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.body().transactionId()).isEqualTo(successIds.iterator().next());
        assertThat(balanceOf(from)).isEqualTo(9_000);
    }

    @Test
    void reusingAKeyWithADifferentRequestIsRejected() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long from = newAccount(alice, 10_000);
        long to = newAccount(bob, 0);
        String key = "reuse-" + UUID.randomUUID();

        payments.transfer(alice, key, new TransferRequest(from, to, 500, "INR"));

        assertThatThrownBy(() -> payments.transfer(alice, key, new TransferRequest(from, to, 700, "INR")))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.getCode()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
                    assertThat(api.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                });
        assertThat(balanceOf(from)).isEqualTo(9_500);
    }
}
