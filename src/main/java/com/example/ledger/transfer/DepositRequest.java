package com.example.ledger.transfer;

import jakarta.validation.constraints.Positive;

/** Demo top-up: money enters the system from the system cash account. amount is in minor units. */
public record DepositRequest(@Positive long amount) {
}
