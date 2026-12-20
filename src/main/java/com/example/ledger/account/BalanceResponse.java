package com.example.ledger.account;

public record BalanceResponse(long accountId, long balance, String currency, boolean cached) {
}
