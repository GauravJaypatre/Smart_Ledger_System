package com.example.ledger.account;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record OpenAccountRequest(@NotBlank @Pattern(regexp = "^[A-Z]{3}$", message = "must be a 3-letter ISO code") String currency) {
}
