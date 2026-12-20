package com.example.ledger.account;

import java.util.List;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.common.PageResponse;
import com.example.ledger.ledger.EntryResponse;
import com.example.ledger.ledger.LedgerEntryRepository;

import jakarta.validation.Valid;

import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final AccountService accountService;
    private final LedgerEntryRepository entries;

    public AccountController(AccountService accountService, LedgerEntryRepository entries) {
        this.accountService = accountService;
        this.entries = entries;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public AccountResponse open(@AuthenticationPrincipal AuthUser user, @Valid @RequestBody OpenAccountRequest request) {
        return accountService.open(user, request.currency());
    }

    @GetMapping
    public List<AccountResponse> mine(@AuthenticationPrincipal AuthUser user) {
        return accountService.listMine(user);
    }

    @GetMapping("/{id}")
    public AccountResponse get(@AuthenticationPrincipal AuthUser user, @PathVariable("id") long id) {
        return accountService.get(user, id);
    }

    @GetMapping("/{id}/balance")
    public BalanceResponse balance(@AuthenticationPrincipal AuthUser user, @PathVariable("id") long id) {
        return accountService.balance(user, id);
    }

    @GetMapping("/{id}/transactions")
    public PageResponse<EntryResponse> history(@AuthenticationPrincipal AuthUser user,
                                               @PathVariable("id") long id,
                                               @RequestParam(name = "page", defaultValue = "0") int page,
                                               @RequestParam(name = "size", defaultValue = "20") int size) {
        accountService.loadAccessible(user, id); // ownership check
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), 100);
        return PageResponse.of(entries.findByAccountIdOrderByIdDesc(id, PageRequest.of(safePage, safeSize))
                .map(EntryResponse::from));
    }
}
