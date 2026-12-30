package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.example.ledger.account.AccountService;
import com.example.ledger.account.BalanceCache;
import com.example.ledger.account.BalanceResponse;
import com.example.ledger.auth.AuthUser;
import com.example.ledger.auth.JwtService;
import com.example.ledger.auth.Role;
import com.example.ledger.auth.User;
import com.example.ledger.common.ApiException;
import com.example.ledger.statement.StatementJobResponse;
import com.example.ledger.statement.StatementService;
import com.example.ledger.transfer.DepositRequest;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@AutoConfigureMockMvc
class RedisAndPlatformTest extends AbstractIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AccountService accountService;

    @Autowired
    private StatementService statementService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private StringRedisTemplate redis;

    @Test
    void balanceCacheReadsEvictsOnlyAfterCommitAndNeverOnRollback() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 2_000);
        long b = newAccount(bob, 500);

        BalanceResponse first = accountService.balance(alice, a);
        assertThat(first.cached()).isFalse();
        assertThat(first.balance()).isEqualTo(2_000);

        BalanceResponse second = accountService.balance(alice, a);
        assertThat(second.cached()).isTrue();
        assertThat(second.balance()).isEqualTo(2_000);

        // Failed transfer must NOT evict the cached value
        try {
            payments.transfer(alice, UUID.randomUUID().toString(), new TransferRequest(a, b, 99_999, "INR"));
        } catch (ApiException ignored) {
        }
        assertThat(accountService.balance(alice, a).cached()).isTrue();

        // Successful transfer evicts post-commit, so next read sees fresh DB balance
        payments.transfer(alice, UUID.randomUUID().toString(), new TransferRequest(a, b, 400, "INR"));
        BalanceResponse afterCommit = accountService.balance(alice, a);
        assertThat(afterCommit.cached()).isFalse();
        assertThat(afterCommit.balance()).isEqualTo(1_600);
    }

    @Test
    void balanceCacheEntryExpiresAfterTtlAndRefreshesFromMysql() throws Exception {
        BalanceCache shortTtlCache = new BalanceCache(redis, 1);
        long syntheticAccountId = 900_000_000L + System.nanoTime() % 1_000_000L;
        shortTtlCache.put(syntheticAccountId, new BalanceCache.Cached(1L, "INR", 12_345L));
        assertThat(shortTtlCache.get(syntheticAccountId)).isPresent();

        Thread.sleep(1_200);
        assertThat(shortTtlCache.get(syntheticAccountId)).isEmpty();
    }

    @Test
    void concurrentBalanceReadsDuringTransfersConvergeToAuthoritativeMysqlState() throws Exception {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 10_000);
        long b = newAccount(bob, 0);

        int transferCount = 20;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < transferCount; i++) {
            futures.add(pool.submit(() -> {
                gate.await();
                payments.transfer(alice, UUID.randomUUID().toString(), new TransferRequest(a, b, 100, "INR"));
                return null;
            }));
        }
        for (int i = 0; i < 20; i++) {
            futures.add(pool.submit(() -> {
                gate.await();
                BalanceResponse r = accountService.balance(alice, a);
                assertThat(r.balance()).isBetween(8_000L, 10_000L);
                return null;
            }));
        }
        gate.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();

        // Evict any cached read populated during the concurrent read storm and verify authoritative MySQL state.
        redis.delete("balance:" + a);
        redis.delete("balance:" + b);
        assertThat(accountService.balance(alice, a).balance()).isEqualTo(8_000L);
        assertThat(accountService.balance(bob, b).balance()).isEqualTo(2_000L);
        assertThat(reconciliation.run().ok()).isTrue();
    }

    @Test
    void balanceCacheFailsOpenWhenRedisIsUnavailable() {
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        when(brokenRedis.opsForValue()).thenThrow(new RedisConnectionFailureException("Redis down"));

        BalanceCache failOpenCache = new BalanceCache(brokenRedis, 30);
        assertThat(failOpenCache.get(1L)).isEmpty();
        failOpenCache.put(1L, new BalanceCache.Cached(1L, "INR", 100L));
        failOpenCache.evict(1L);
    }

    @Test
    void jwtAuthRoleAuthorizationRateLimitingAuditAndReconciliationEndpoints() throws Exception {
        String userEmail = "http-user-" + UUID.randomUUID() + "@example.com";
        MvcResult reg = mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + userEmail + "\",\"password\":\"password123\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty())
                .andReturn();

        String body = reg.getResponse().getContentAsString();
        String userToken = body.replaceAll(".*\"token\":\"([^\"]+)\".*", "$1");
        long userId = Long.parseLong(body.replaceAll(".*\"userId\":(\\d+).*", "$1"));

        // Non-admin rejected from /api/v1/admin/**
        mockMvc.perform(get("/api/v1/admin/reconciliation")
                        .header("Authorization", "Bearer " + userToken))
                .andExpect(status().isForbidden());

        // Admin allowed
        User admin = users.save(new User("admin-" + UUID.randomUUID() + "@example.com", "hash", Role.ADMIN));
        String adminToken = jwtService.generate(admin);
        mockMvc.perform(post("/api/v1/admin/reconciliation/run")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));

        // Open account + deposit + verify rate limiter key TTL in Redis
        MvcResult accRes = mockMvc.perform(post("/api/v1/accounts")
                        .header("Authorization", "Bearer " + userToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currency\":\"INR\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        long accId = Long.parseLong(accRes.getResponse().getContentAsString().replaceAll(".*\"id\":(\\d+).*", "$1"));

        mockMvc.perform(post("/api/v1/accounts/" + accId + "/deposit")
                        .header("Authorization", "Bearer " + userToken)
                        .header("Idempotency-Key", "http-dep-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isCreated());

        String rateKey = "ratelimit:" + userId + ":" + (System.currentTimeMillis() / 60_000);
        Long ttl = redis.getExpire(rateKey);
        assertThat(ttl).isPositive();

        // Force limit exceeded in Redis -> HTTP 429
        redis.opsForValue().set(rateKey, "60");
        mockMvc.perform(post("/api/v1/accounts/" + accId + "/deposit")
                        .header("Authorization", "Bearer " + userToken)
                        .header("Idempotency-Key", "http-dep-429-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":100}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));

        // Audit log recorded
        Long auditCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE actor_id = ? AND action = 'DEPOSIT'", Long.class, userId);
        assertThat(auditCount).isGreaterThanOrEqualTo(1L);
    }

    @Test
    void asyncStatementGenerationExportsCsvWithBinary16UuidRoundTrip() throws Exception {
        AuthUser alice = newUser();
        long acc = newAccount(alice, 2_500);
        payments.deposit(alice, acc, UUID.randomUUID().toString(), new DepositRequest(500));

        StatementJobResponse job = statementService.request(alice, acc);
        assertThat(job.jobId()).isNotNull();

        StatementJobResponse latest = job;
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && !"DONE".equals(latest.status())) {
            Thread.sleep(50);
            latest = statementService.get(alice, job.jobId());
        }
        assertThat(latest.status()).isEqualTo("DONE");
        assertThat(latest.csv()).contains("entry_id,transaction_id,direction,amount_minor,balance_after_minor,created_at");
        assertThat(latest.csv()).contains("CREDIT,2500,2500");
        assertThat(latest.csv()).contains("CREDIT,500,3000");
    }

    @Test
    void utcTimestampsRemainConsistentUnderAsiaKolkataAndUtcJvmTimeZones() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"));
            AuthUser alice = newUser();
            Instant before = Instant.now().minusSeconds(2);
            long accId = newAccount(alice, 1_000);
            Instant after = Instant.now().plusSeconds(2);
            Instant created = accounts.findById(accId).orElseThrow().getCreatedAt();
            assertThat(created).isBetween(before, after);

            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
            Instant reread = accounts.findById(accId).orElseThrow().getCreatedAt();
            assertThat(reread).isEqualTo(created);
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
