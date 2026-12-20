package com.example.ledger.ledger;

import java.time.Instant;

public record EntryResponse(long id, long transactionId, String direction, long amount, long balanceAfter,
                            Instant createdAt) {

    public static EntryResponse from(LedgerEntry e) {
        return new EntryResponse(e.getId(), e.getTransactionId(), e.getDirection().name(), e.getAmount(),
                e.getBalanceAfter(), e.getCreatedAt());
    }
}
