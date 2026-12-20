package com.example.ledger.account;

import java.time.Duration;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Redis cache for balance READS only. A transfer is always validated against the locked database row,
 * never against this cache. If Redis is down the cache is simply skipped (fail-open).
 */
@Component
public class BalanceCache {

    public record Cached(long ownerId, String currency, long balance) {
    }

    private static final Logger log = LoggerFactory.getLogger(BalanceCache.class);

    private final StringRedisTemplate redis;
    private final Duration ttl;

    public BalanceCache(StringRedisTemplate redis, @Value("${app.cache.balance-ttl-seconds:30}") long ttlSeconds) {
        this.redis = redis;
        this.ttl = Duration.ofSeconds(ttlSeconds);
    }

    private static String key(long accountId) {
        return "balance:" + accountId;
    }

    public Optional<Cached> get(long accountId) {
        try {
            String value = redis.opsForValue().get(key(accountId));
            if (value == null) {
                return Optional.empty();
            }
            String[] p = value.split(",");
            return Optional.of(new Cached(Long.parseLong(p[0]), p[1], Long.parseLong(p[2])));
        } catch (RuntimeException e) {
            log.warn("Balance cache read failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    public void put(long accountId, Cached cached) {
        try {
            redis.opsForValue().set(key(accountId), cached.ownerId() + "," + cached.currency() + "," + cached.balance(), ttl);
        } catch (RuntimeException e) {
            log.warn("Balance cache write failed: {}", e.getMessage());
        }
    }

    public void evict(long accountId) {
        try {
            redis.delete(key(accountId));
        } catch (RuntimeException e) {
            log.warn("Balance cache evict failed: {}", e.getMessage());
        }
    }

    /** Evicts after the surrounding transaction commits, so readers cannot re-cache a pre-commit value. */
    public void evictAfterCommit(long... accountIds) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    for (long id : accountIds) {
                        evict(id);
                    }
                }
            });
        } else {
            for (long id : accountIds) {
                evict(id);
            }
        }
    }
}
