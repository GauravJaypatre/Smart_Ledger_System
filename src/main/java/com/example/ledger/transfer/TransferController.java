package com.example.ledger.transfer;

import com.example.ledger.auth.AuthUser;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class TransferController {

    private final PaymentFacade payments;

    public TransferController(PaymentFacade payments) {
        this.payments = payments;
    }

    @PostMapping("/transfers")
    public ResponseEntity<TransactionResponse> transfer(@AuthenticationPrincipal AuthUser user,
                                                        @RequestHeader("Idempotency-Key") String key,
                                                        @Valid @RequestBody TransferRequest request) {
        return toResponse(payments.transfer(user, key, request));
    }

    @PostMapping("/accounts/{id}/deposit")
    public ResponseEntity<TransactionResponse> deposit(@AuthenticationPrincipal AuthUser user,
                                                       @PathVariable("id") long accountId,
                                                       @RequestHeader("Idempotency-Key") String key,
                                                       @Valid @RequestBody DepositRequest request) {
        return toResponse(payments.deposit(user, accountId, key, request));
    }

    private ResponseEntity<TransactionResponse> toResponse(Result<TransactionResponse> result) {
        return ResponseEntity.status(result.replayed() ? 200 : 201)
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(result.body());
    }
}
