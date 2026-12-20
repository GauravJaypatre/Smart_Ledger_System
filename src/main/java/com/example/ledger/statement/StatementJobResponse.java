package com.example.ledger.statement;

import java.time.Instant;
import java.util.UUID;

public record StatementJobResponse(UUID jobId, long accountId, String status, String csv, String error,
                                   Instant createdAt, Instant completedAt) {

    public static StatementJobResponse from(StatementJob j) {
        return new StatementJobResponse(j.getId(), j.getAccountId(), j.getStatus().name(), j.getContent(),
                j.getError(), j.getCreatedAt(), j.getCompletedAt());
    }
}
