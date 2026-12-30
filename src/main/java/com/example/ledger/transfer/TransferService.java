package com.example.ledger.transfer;

import java.util.Map;

import com.example.ledger.account.Account;
import com.example.ledger.account.AccountRepository;
import com.example.ledger.account.AccountStatus;
import com.example.ledger.account.AccountType;
import com.example.ledger.account.BalanceCache;
import com.example.ledger.audit.AuditService;
import com.example.ledger.auth.AuthUser;
import com.example.ledger.common.ApiException;
import com.example.ledger.idempotency.IdempotencyContext;
import com.example.ledger.idempotency.IdempotencyService;
import com.example.ledger.ledger.LedgerTransaction;
import com.example.ledger.ledger.LedgerTransactionRepository;
import com.example.ledger.ledger.TxType;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The money-moving core. Each public method is ONE database transaction (READ COMMITTED):
 * lock accounts individually in ascending id order -> validate -> save transaction & update balances ->
 * flush JPA state -> invoke atomic MySQL posting procedure -> audit -> mark idempotency key COMPLETED.
 * Any exception rolls everything back.
 */
@Service
public class TransferService {

    private final AccountRepository accounts;
    private final LedgerTransactionRepository transactions;
    private final AuditService audit;
    private final IdempotencyService idempotency;
    private final BalanceCache balanceCache;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbc;

    public TransferService(AccountRepository accounts,
                           LedgerTransactionRepository transactions,
                           AuditService audit,
                           IdempotencyService idempotency,
                           BalanceCache balanceCache,
                           ObjectMapper objectMapper,
                           JdbcTemplate jdbc) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.audit = audit;
        this.idempotency = idempotency;
        this.balanceCache = balanceCache;
        this.objectMapper = objectMapper;
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransactionResponse transfer(AuthUser user, TransferRequest req, IdempotencyContext ctx) {
        if (req.amount() <= 0) {
            throw ApiException.badRequest("INVALID_AMOUNT", "Amount must be positive");
        }
        if (req.fromAccountId().equals(req.toAccountId())) {
            throw ApiException.badRequest("SAME_ACCOUNT", "Source and destination must differ");
        }

        Map<Long, Account> locked = lockAccounts(req.fromAccountId(), req.toAccountId());
        Account from = locked.get(req.fromAccountId());
        Account to = locked.get(req.toAccountId());

        if (from.getUserId() == null || from.getUserId() != user.userId()) {
            throw ApiException.forbidden("NOT_ACCOUNT_OWNER", "You can only transfer from your own account");
        }
        if (to.getType() != AccountType.CUSTOMER) {
            throw ApiException.badRequest("INVALID_DESTINATION", "Destination must be a customer account");
        }
        requireActive(from);
        requireActive(to);
        if (!from.getCurrency().equals(to.getCurrency()) || !from.getCurrency().equals(req.currency())) {
            throw ApiException.badRequest("CURRENCY_MISMATCH", "Both accounts and the request must use the same currency");
        }
        if (from.getBalance() < req.amount()) {
            throw ApiException.unprocessable("INSUFFICIENT_FUNDS", "Insufficient funds");
        }

        LedgerTransaction tx = transactions.saveAndFlush(new LedgerTransaction(TxType.TRANSFER, user.userId()));
        postBalanced(tx, from, to, req.amount());

        audit.record(user.userId(), "TRANSFER", "transaction", tx.getId(),
                "from=" + from.getId() + " to=" + to.getId() + " amount=" + req.amount() + " " + from.getCurrency());

        TransactionResponse response = new TransactionResponse(tx.getId(), tx.getReference(), tx.getType().name(),
                tx.getStatus().name(), from.getId(), to.getId(), req.amount(), from.getCurrency(), tx.getCreatedAt());
        finish(ctx, response, from.getId(), to.getId());
        return response;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransactionResponse deposit(AuthUser user, long accountId, DepositRequest req, IdempotencyContext ctx) {
        if (req.amount() <= 0) {
            throw ApiException.badRequest("INVALID_AMOUNT", "Amount must be positive");
        }
        // Scalar lookups only (no entity loading) so the later lock query returns fresh state.
        String currency = accounts.findCurrencyById(accountId)
                .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "Account not found: " + accountId));
        long systemId = accounts.findIdByTypeAndCurrency(AccountType.SYSTEM, currency)
                .orElseThrow(() -> ApiException.badRequest("UNSUPPORTED_CURRENCY", "No system account for " + currency));

        Map<Long, Account> locked = lockAccounts(accountId, systemId);
        Account target = locked.get(accountId);
        Account system = locked.get(systemId);

        if (target.getType() != AccountType.CUSTOMER) {
            throw ApiException.badRequest("INVALID_DESTINATION", "Deposits go to customer accounts only");
        }
        if (target.getUserId() == null || target.getUserId() != user.userId()) {
            throw ApiException.forbidden("NOT_ACCOUNT_OWNER", "You can only deposit into your own account");
        }
        requireActive(target);

        LedgerTransaction tx = transactions.saveAndFlush(new LedgerTransaction(TxType.DEPOSIT, user.userId()));
        postBalanced(tx, system, target, req.amount());

        audit.record(user.userId(), "DEPOSIT", "transaction", tx.getId(),
                "to=" + target.getId() + " amount=" + req.amount() + " " + currency);

        TransactionResponse response = new TransactionResponse(tx.getId(), tx.getReference(), tx.getType().name(),
                tx.getStatus().name(), system.getId(), target.getId(), req.amount(), currency, tx.getCreatedAt());
        finish(ctx, response, system.getId(), target.getId());
        return response;
    }

    /** Locks the two accounts individually in deterministic ascending primary-key order. */
    private Map<Long, Account> lockAccounts(long a, long b) {
        long firstId = Math.min(a, b);
        long secondId = Math.max(a, b);
        Account first = accounts.lockById(firstId)
                .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "One of the accounts does not exist"));
        if (firstId == secondId) {
            return Map.of(firstId, first);
        }
        Account second = accounts.lockById(secondId)
                .orElseThrow(() -> ApiException.notFound("ACCOUNT_NOT_FOUND", "One of the accounts does not exist"));
        return Map.of(firstId, first, secondId, second);
    }

    private void requireActive(Account account) {
        if (account.getStatus() != AccountStatus.ACTIVE) {
            throw ApiException.unprocessable("ACCOUNT_NOT_ACTIVE", "Account " + account.getId() + " is " + account.getStatus());
        }
    }

    /**
     * Updates both account balances with overflow-safe arithmetic, flushes JPA changes to MySQL,
     * and invokes the atomic double-entry posting stored procedure on the same transaction connection.
     */
    private void postBalanced(LedgerTransaction tx, Account debitAccount, Account creditAccount, long amount) {
        long debitBalanceAfter = Math.subtractExact(debitAccount.getBalance(), amount);
        long creditBalanceAfter = Math.addExact(creditAccount.getBalance(), amount);
        debitAccount.setBalance(debitBalanceAfter);
        creditAccount.setBalance(creditBalanceAfter);
        accounts.flush();

        jdbc.update("CALL post_balanced_ledger_entries(?, ?, ?, ?, ?, ?)",
                tx.getId(), debitAccount.getId(), creditAccount.getId(), amount, debitBalanceAfter, creditBalanceAfter);
    }

    private void finish(IdempotencyContext ctx, TransactionResponse response, long accountA, long accountB) {
        try {
            idempotency.complete(ctx, objectMapper.writeValueAsString(response));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialise response", e);
        }
        balanceCache.evictAfterCommit(accountA, accountB);
    }
}
