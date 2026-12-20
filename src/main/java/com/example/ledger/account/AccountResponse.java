package com.example.ledger.account;

import java.time.Instant;

public record AccountResponse(long id, String currency, String type, String status, long balance, Instant createdAt) {

    public static AccountResponse from(Account a) {
        return new AccountResponse(a.getId(), a.getCurrency(), a.getType().name(), a.getStatus().name(),
                a.getBalance(), a.getCreatedAt());
    }
}
