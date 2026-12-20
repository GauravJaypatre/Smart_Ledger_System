package com.example.ledger.statement;

import java.util.UUID;

import com.example.ledger.auth.AuthUser;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class StatementController {

    private final StatementService statements;

    public StatementController(StatementService statements) {
        this.statements = statements;
    }

    @PostMapping("/accounts/{id}/statements")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public StatementJobResponse request(@AuthenticationPrincipal AuthUser user, @PathVariable("id") long accountId) {
        return statements.request(user, accountId);
    }

    @GetMapping("/statements/{jobId}")
    public StatementJobResponse get(@AuthenticationPrincipal AuthUser user, @PathVariable("jobId") UUID jobId) {
        return statements.get(user, jobId);
    }
}
