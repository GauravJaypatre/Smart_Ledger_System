package com.example.ledger.auth;

/** The authenticated caller, rebuilt from the JWT on every request (stateless). */
public record AuthUser(long userId, String email, Role role) {
}
