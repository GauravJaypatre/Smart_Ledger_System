package com.example.ledger.transfer;

import java.util.function.Function;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.common.ApiException;
import com.example.ledger.common.Hashing;
import com.example.ledger.idempotency.IdempotencyContext;
import com.example.ledger.idempotency.IdempotencyService;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;

/**
 * Wraps TransferService with idempotency. Deliberately NOT @Transactional: claiming the key must commit
 * on its own (so concurrent duplicates see it), and the business transaction is TransferService's.
 */
@Service
public class PaymentFacade {

    private final IdempotencyService idempotency;
    private final TransferService transfers;
    private final ObjectMapper objectMapper;

    public PaymentFacade(IdempotencyService idempotency, TransferService transfers, ObjectMapper objectMapper) {
        this.idempotency = idempotency;
        this.transfers = transfers;
        this.objectMapper = objectMapper;
    }

    public Result<TransactionResponse> transfer(AuthUser user, String key, TransferRequest req) {
        validateKey(key);
        String hash = Hashing.sha256Hex("TRANSFER|" + req.fromAccountId() + "|" + req.toAccountId()
                + "|" + req.amount() + "|" + req.currency());
        return execute(user, key, hash, ctx -> transfers.transfer(user, req, ctx));
    }

    public Result<TransactionResponse> deposit(AuthUser user, long accountId, String key, DepositRequest req) {
        validateKey(key);
        String hash = Hashing.sha256Hex("DEPOSIT|" + accountId + "|" + req.amount());
        return execute(user, key, hash, ctx -> transfers.deposit(user, accountId, req, ctx));
    }

    private Result<TransactionResponse> execute(AuthUser user, String key, String hash,
                                                Function<IdempotencyContext, TransactionResponse> action) {
        IdempotencyService.Outcome outcome = idempotency.begin(user.userId(), key, hash);
        switch (outcome.state()) {
            case MISMATCH:
                throw ApiException.unprocessable("IDEMPOTENCY_KEY_REUSED",
                        "This Idempotency-Key was already used with a different request");
            case IN_PROGRESS:
                throw ApiException.conflict("REQUEST_IN_PROGRESS",
                        "A request with this Idempotency-Key is still being processed");
            case REPLAY:
                return new Result<>(parse(outcome.responseBody()), true);
            default:
                break; // CLAIMED: we own this key, run the operation
        }
        try {
            TransactionResponse response = action.apply(new IdempotencyContext(user.userId(), key));
            return new Result<>(response, false);
        } catch (RuntimeException e) {
            idempotency.release(user.userId(), key); // allow the client to retry with the same key
            throw e;
        }
    }

    private TransactionResponse parse(String json) {
        try {
            return objectMapper.readValue(json, TransactionResponse.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Stored idempotent response is unreadable", e);
        }
    }

    private void validateKey(String key) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw ApiException.badRequest("INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 1 to 128 characters");
        }
    }
}
