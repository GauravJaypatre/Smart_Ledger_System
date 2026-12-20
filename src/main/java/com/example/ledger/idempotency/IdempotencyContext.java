package com.example.ledger.idempotency;

/** Identifies the idempotency row a business transaction must mark COMPLETED before it commits. */
public record IdempotencyContext(long userId, String key) {
}
