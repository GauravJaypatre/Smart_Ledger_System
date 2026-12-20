package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.recon.ReconciliationResult;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.Test;

class ConcurrentTransfersTest extends AbstractIntegrationTest {

    @Test
    void hundredConcurrentTransfersKeepTotalMoneyConstantAndBalancesNonNegative() throws Exception {
        final int accountCount = 5;
        final long opening = 100_000;
        final int tasks = 100;

        List<AuthUser> owners = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < accountCount; i++) {
            AuthUser owner = newUser();
            owners.add(owner);
            ids.add(newAccount(owner, opening));
        }

        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            futures.add(pool.submit(() -> {
                startGate.await(); // release all threads at once to maximise contention
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                int from = rnd.nextInt(accountCount);
                int to = (from + 1 + rnd.nextInt(accountCount - 1)) % accountCount;
                long amount = 1 + rnd.nextInt(500);
                payments.transfer(owners.get(from), UUID.randomUUID().toString(),
                        new TransferRequest(ids.get(from), ids.get(to), amount, "INR"));
                return null;
            }));
        }
        startGate.countDown();
        for (Future<Object> f : futures) {
            f.get(60, TimeUnit.SECONDS); // rethrows if any transfer failed
        }
        pool.shutdown();

        long total = 0;
        for (long id : ids) {
            long balance = balanceOf(id);
            assertThat(balance).isGreaterThanOrEqualTo(0);
            total += balance;
        }
        assertThat(total).isEqualTo(accountCount * opening);

        ReconciliationResult result = reconciliation.run();
        assertThat(result.ok()).isTrue();
    }
}
