package com.example.ledger.transfer;

/** The response body plus whether it was replayed from a previous identical request. */
public record Result<T>(T body, boolean replayed) {
}
