package com.example.ledger.account;

import java.util.List;
import java.util.Optional;

import com.example.ledger.audit.AuditService;
import com.example.ledger.auth.AuthUser;
import com.example.ledger.auth.Role;
import com.example.ledger.common.ApiException;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {

    private final AccountRepository accounts;
    private final AuditService audit;
    private final BalanceCache cache;

    public AccountService(AccountRepository accounts, AuditService audit, BalanceCache cache) {
        this.accounts = accounts;
        this.audit = audit;
        this.cache = cache;
    }

    @Transactional
    public AccountResponse open(AuthUser user, String currency) {
        if (accounts.findIdByTypeAndCurrency(AccountType.SYSTEM, currency).isEmpty()) {
            throw ApiException.badRequest("UNSUPPORTED_CURRENCY", "Currency not supported: " + currency);
        }
        Account account = accounts.save(Account.customer(user.userId(), currency));
        audit.record(user.userId(), "ACCOUNT_OPENED", "account", account.getId(), currency);
        return AccountResponse.from(account);
    }

    @Transactional(readOnly = true)
    public List<AccountResponse> listMine(AuthUser user) {
        return accounts.findByUserIdOrderById(user.userId()).stream().map(AccountResponse::from).toList();
    }

    @Transactional(readOnly = true)
    public AccountResponse get(AuthUser user, long accountId) {
        return AccountResponse.from(loadAccessible(user, accountId));
    }

    /** Balance read: served from Redis when possible. Ownership is checked against the cached owner id. */
    public BalanceResponse balance(AuthUser user, long accountId) {
        Optional<BalanceCache.Cached> hit = cache.get(accountId);
        if (hit.isPresent()) {
            BalanceCache.Cached c = hit.get();
            checkAccess(user, c.ownerId() < 0 ? null : c.ownerId());
            return new BalanceResponse(accountId, c.balance(), c.currency(), true);
        }
        Account a = loadAccessible(user, accountId);
        long owner = a.getUserId() == null ? -1L : a.getUserId();
        cache.put(accountId, new BalanceCache.Cached(owner, a.getCurrency(), a.getBalance()));
        return new BalanceResponse(accountId, a.getBalance(), a.getCurrency(), false);
    }

    /** Loads an account and verifies the caller owns it (ADMIN may read any account). */
    @Transactional(readOnly = true)
    public Account loadAccessible(AuthUser user, long accountId) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "Account not found: " + accountId));
        checkAccess(user, account.getUserId());
        return account;
    }

    private void checkAccess(AuthUser user, Long ownerId) {
        boolean admin = user.role() == Role.ADMIN;
        boolean owner = ownerId != null && ownerId == user.userId();
        if (!admin && !owner) {
            throw ApiException.forbidden("NOT_ACCOUNT_OWNER", "You do not have access to this account");
        }
    }
}
