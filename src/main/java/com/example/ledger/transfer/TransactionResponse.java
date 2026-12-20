package com.example.ledger.transfer;

import java.time.Instant;

public record TransactionResponse(long transactionId, String reference, String type, String status,
                                  long fromAccountId, long toAccountId, long amount, String currency,
                                  Instant createdAt) {
}
