package com.example.ledger.auth;

public record AuthResponse(String token, long userId, String role) {
}
