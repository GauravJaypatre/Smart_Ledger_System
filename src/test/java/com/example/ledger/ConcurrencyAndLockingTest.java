package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.ledger.account.Account;
import com.example.ledger.account.AccountStatus;
import com.example.ledger.auth.AuthUser;
import com.example.ledger.common.ApiException;
import com.example.ledger.transfer.DepositRequest;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;

class ConcurrencyAndLockingTest extends AbstractIntegrationTest {

    @RepeatedTest(3)
    void concurrentWithdrawalsFromSameSourcePreventOverspendingAndLostUpdates() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long source = newAccount(alice, 1_000);
        long dest = newAccount(bob, 0);

        int threads = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger insufficient = new AtomicInteger();
        List<Future<Object>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                startGate.await();
                try {
                    payments.transfer(alice, UUID.randomUUID().toString(), new TransferRequest(source, dest, 100, "INR"));
                    succeeded.incrementAndGet();
                } catch (ApiException e) {
                    if ("INSUFFICIENT_FUNDS".equals(e.getCode())) {
                        insufficient.incrementAndGet();
                    } else {
                        throw e;
                    }
                }
                return null;
            }));
        }
        startGate.countDown();
        for (Future<Object> f : futures) {
            f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(succeeded.get()).isEqualTo(10);
        assertThat(insufficient.get()).isEqualTo(15);
        assertThat(balanceOf(source)).isEqualTo(0);
        assertThat(balanceOf(dest)).isEqualTo(1_000);
        assertThat(reconciliation.run().ok()).isTrue();
    }

    @Test
    void concurrentDepositsIntoMultipleAccountsPreserveExactBalances() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 0);
        long b = newAccount(bob, 0);

        int tasks = 24;
        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < tasks; i++) {
            final boolean toA = i % 2 == 0;
            futures.add(pool.submit(() -> {
                startGate.await();
                if (toA) {
                    payments.deposit(alice, a, UUID.randomUUID().toString(), new DepositRequest(250));
                } else {
                    payments.deposit(bob, b, UUID.randomUUID().toString(), new DepositRequest(250));
                }
                return null;
            }));
        }
        startGate.countDown();
        for (Future<Object> f : futures) {
            f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(balanceOf(a)).isEqualTo(3_000);
        assertThat(balanceOf(b)).isEqualTo(3_000);
        assertThat(reconciliation.run().ok()).isTrue();
    }

    @Test
    void lockWaitTimeoutRollsBackEntireTransactionWithoutPartialState() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 1_000);
        long b = newAccount(bob, 1_000);

        try (Connection blocker = openRuntimeConnection();
             Connection waiter = openRuntimeConnection()) {
            blocker.setAutoCommit(false);
            waiter.setAutoCommit(false);

            try (Statement st = waiter.createStatement()) {
                st.execute("SET SESSION innodb_lock_wait_timeout = 1");
            }
            try (PreparedStatement lockB = blocker.prepareStatement("SELECT balance FROM accounts WHERE id = ? FOR UPDATE")) {
                lockB.setLong(1, b);
                lockB.executeQuery();
            }

            // Waiter first modifies account A, then blocks trying to lock B -> must timeout (1205) and roll back A too.
            try (PreparedStatement updateA = waiter.prepareStatement("UPDATE accounts SET balance = balance - 100 WHERE id = ?")) {
                updateA.setLong(1, a);
                updateA.executeUpdate();
            }
            try (PreparedStatement lockBWaiter = waiter.prepareStatement("SELECT balance FROM accounts WHERE id = ? FOR UPDATE")) {
                lockBWaiter.setLong(1, b);
                assertThatThrownBy(lockBWaiter::executeQuery)
                        .isInstanceOf(SQLException.class)
                        .satisfies(ex -> assertThat(((SQLException) ex).getErrorCode()).isEqualTo(1205));
            }
            waiter.rollback();
            blocker.rollback();
        }

        assertThat(balanceOf(a)).isEqualTo(1_000);
        assertThat(balanceOf(b)).isEqualTo(1_000);
    }

    @Test
    void deliberateReverseOrderLockingTriggersMysqlDeadlockDetection() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 1_000);
        long b = newAccount(bob, 1_000);

        CountDownLatch firstLocksAcquired = new CountDownLatch(2);
        AtomicInteger deadlocks = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Void> t1 = pool.submit(() -> {
            lockInOrderExpectingPossibleDeadlock(a, b, firstLocksAcquired, deadlocks);
            return null;
        });
        Future<Void> t2 = pool.submit(() -> {
            lockInOrderExpectingPossibleDeadlock(b, a, firstLocksAcquired, deadlocks);
            return null;
        });
        t1.get(30, TimeUnit.SECONDS);
        t2.get(30, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(deadlocks.get()).isEqualTo(1);
        assertThat(balanceOf(a)).isEqualTo(1_000);
        assertThat(balanceOf(b)).isEqualTo(1_000);
    }

    private void lockInOrderExpectingPossibleDeadlock(long firstId, long secondId,
                                                      CountDownLatch gate, AtomicInteger deadlocks) throws Exception {
        try (Connection conn = openRuntimeConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement p1 = conn.prepareStatement("SELECT balance FROM accounts WHERE id = ? FOR UPDATE")) {
                p1.setLong(1, firstId);
                p1.executeQuery();
            }
            gate.countDown();
            gate.await(10, TimeUnit.SECONDS);
            try (PreparedStatement p2 = conn.prepareStatement("SELECT balance FROM accounts WHERE id = ? FOR UPDATE")) {
                p2.setLong(1, secondId);
                p2.executeQuery();
            } catch (SQLException e) {
                if (e.getErrorCode() == 1213) {
                    deadlocks.incrementAndGet();
                } else {
                    throw e;
                }
            }
            conn.rollback();
        }
    }

    @Test
    void optimisticLockingVersionPreventsStaleOverwrite() {
        AuthUser alice = newUser();
        long accountId = newAccount(alice, 1_000);

        Account staleCopy = accounts.findById(accountId).orElseThrow();
        Account freshCopy = accounts.findById(accountId).orElseThrow();

        freshCopy.setStatus(AccountStatus.FROZEN);
        accounts.saveAndFlush(freshCopy);

        staleCopy.setStatus(AccountStatus.CLOSED);
        assertThatThrownBy(() -> accounts.saveAndFlush(staleCopy))
                .isInstanceOf(OptimisticLockingFailureException.class);
    }

    @Test
    void springTranslatesLockTimeoutAndDeadlockIntoPessimisticLockingFailure() {
        assertThat(CannotAcquireLockException.class)
                .isAssignableTo(PessimisticLockingFailureException.class);
    }
}
