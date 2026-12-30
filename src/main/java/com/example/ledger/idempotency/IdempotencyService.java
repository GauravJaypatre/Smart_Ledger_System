package com.example.ledger.idempotency;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Makes money-moving requests safe to retry.
 *
 * Flow (see PaymentFacade): begin() claims the key with an atomic INSERT guarded by uq_idempotency
 * (handling DuplicateKeyException precisely without suppressing unrelated errors); the business transaction
 * calls complete() as its last step so the "completed" marker commits atomically with the ledger entries;
 * on failure the facade calls release() so the client may retry the same key.
 */
@Service
public class IdempotencyService {

    public enum State {CLAIMED, REPLAY, IN_PROGRESS, MISMATCH}

    public record Outcome(State state, String responseBody) {
    }

    private final JdbcTemplate jdbc;
    private final long inProgressTimeoutSeconds;

    public IdempotencyService(JdbcTemplate jdbc,
                              @Value("${app.idempotency.in-progress-timeout-seconds:300}") long inProgressTimeoutSeconds) {
        this.jdbc = jdbc;
        this.inProgressTimeoutSeconds = inProgressTimeoutSeconds;
    }

    public Outcome begin(long userId, String key, String requestHash) {
        // Remove an abandoned claim (the process died before committing). Safe: its business transaction never committed.
        jdbc.update("DELETE FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ? "
                        + "AND status = 'IN_PROGRESS' AND created_at < ?",
                userId, key, Timestamp.from(Instant.now().minusSeconds(inProgressTimeoutSeconds)));

        for (int attempt = 0; attempt < 3; attempt++) {
            boolean claimed = false;
            try {
                jdbc.update("INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, status) "
                                + "VALUES (?, ?, ?, 'IN_PROGRESS')",
                        userId, key, requestHash);
                claimed = true;
            } catch (DuplicateKeyException ignored) {
                // Another request already inserted (user_id, idempotency_key); inspect its state below.
            }
            if (claimed) {
                return new Outcome(State.CLAIMED, null);
            }
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT request_hash, status, response_body FROM idempotency_keys "
                            + "WHERE user_id = ? AND idempotency_key = ?", userId, key);
            if (rows.isEmpty()) {
                continue; // the other request failed and released its claim between our INSERT and SELECT: try again
            }
            Map<String, Object> row = rows.get(0);
            if (!requestHash.equals(row.get("request_hash"))) {
                return new Outcome(State.MISMATCH, null);
            }
            if ("COMPLETED".equals(row.get("status"))) {
                return new Outcome(State.REPLAY, (String) row.get("response_body"));
            }
            return new Outcome(State.IN_PROGRESS, null);
        }
        return new Outcome(State.IN_PROGRESS, null);
    }

    /** Must be called inside the business transaction (it shares that transaction's connection). */
    public void complete(IdempotencyContext ctx, String responseBody) {
        int updated = jdbc.update("UPDATE idempotency_keys SET status = 'COMPLETED', response_body = ?, "
                        + "completed_at = UTC_TIMESTAMP(6) WHERE user_id = ? AND idempotency_key = ? AND status = 'IN_PROGRESS'",
                responseBody, ctx.userId(), ctx.key());
        if (updated != 1) {
            throw new IllegalStateException("Idempotency claim missing for key " + ctx.key());
        }
    }

    public void release(long userId, String key) {
        jdbc.update("DELETE FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ? AND status = 'IN_PROGRESS'",
                userId, key);
    }

    /** Keys are only needed for the retry window; completed keys older than 24h are purged hourly. */
    @Scheduled(cron = "0 0 * * * *")
    public void purgeOldKeys() {
        jdbc.update("DELETE FROM idempotency_keys WHERE status = 'COMPLETED' AND completed_at < ?",
                Timestamp.from(Instant.now().minusSeconds(24 * 3600)));
    }
}
