package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.Test;

/** A->B and B->A at the same time is the classic deadlock. Locking accounts in ascending id order prevents it. */
class DeadlockTest extends AbstractIntegrationTest {

    @Test
    void oppositeDirectionTransfersDoNotDeadlock() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 10_000);
        long b = newAccount(bob, 10_000);

        int tasks = 200;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            final boolean aToB = i % 2 == 0;
            futures.add(pool.submit(() -> {
                startGate.await();
                if (aToB) {
                    payments.transfer(alice, UUID.randomUUID().toString(), new TransferRequest(a, b, 1, "INR"));
                } else {
                    payments.transfer(bob, UUID.randomUUID().toString(), new TransferRequest(b, a, 1, "INR"));
                }
                return null;
            }));
        }
        startGate.countDown();
        for (Future<Object> f : futures) {
            f.get(60, TimeUnit.SECONDS); // a deadlock would surface here as a timeout or a failed transfer
        }
        pool.shutdown();

        assertThat(balanceOf(a) + balanceOf(b)).isEqualTo(20_000);
        assertThat(reconciliation.run().ok()).isTrue();
    }
}
