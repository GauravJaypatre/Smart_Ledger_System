package com.example.ledger.transfer;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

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
import com.example.ledger.ledger.Direction;
import com.example.ledger.ledger.LedgerEntry;
import com.example.ledger.ledger.LedgerEntryRepository;
import com.example.ledger.ledger.LedgerTransaction;
import com.example.ledger.ledger.LedgerTransactionRepository;
import com.example.ledger.ledger.TxType;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The money-moving core. Each public method is ONE database transaction:
 * lock accounts (ascending id) -> validate -> write ledger entries -> update balances ->
 * audit -> mark idempotency key COMPLETED. Any exception rolls everything back.
 */
@Service
public class TransferService {

    private final AccountRepository accounts;
    private final LedgerTransactionRepository transactions;
    private final LedgerEntryRepository entries;
    private final AuditService audit;
    private final IdempotencyService idempotency;
    private final BalanceCache balanceCache;
    private final ObjectMapper objectMapper;

    public TransferService(AccountRepository accounts,
                           LedgerTransactionRepository transactions,
                           LedgerEntryRepository entries,
                           AuditService audit,
                           IdempotencyService idempotency,
                           BalanceCache balanceCache,
                           ObjectMapper objectMapper) {
        this.accounts = accounts;
        this.transactions = transactions;
        this.entries = entries;
        this.audit = audit;
        this.idempotency = idempotency;
        this.balanceCache = balanceCache;
        this.objectMapper = objectMapper;
    }

    @Transactional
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

        LedgerTransaction tx = transactions.save(new LedgerTransaction(TxType.TRANSFER, user.userId()));
        post(tx, from, Direction.DEBIT, req.amount());
        post(tx, to, Direction.CREDIT, req.amount());

        audit.record(user.userId(), "TRANSFER", "transaction", tx.getId(),
                "from=" + from.getId() + " to=" + to.getId() + " amount=" + req.amount() + " " + from.getCurrency());

        TransactionResponse response = new TransactionResponse(tx.getId(), tx.getReference(), tx.getType().name(),
                tx.getStatus().name(), from.getId(), to.getId(), req.amount(), from.getCurrency(), tx.getCreatedAt());
        finish(ctx, response, from.getId(), to.getId());
        return response;
    }

    @Transactional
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

        LedgerTransaction tx = transactions.save(new LedgerTransaction(TxType.DEPOSIT, user.userId()));
        post(tx, system, Direction.DEBIT, req.amount());   // cash enters the system
        post(tx, target, Direction.CREDIT, req.amount());  // customer is credited

        audit.record(user.userId(), "DEPOSIT", "transaction", tx.getId(),
                "to=" + target.getId() + " amount=" + req.amount() + " " + currency);

        TransactionResponse response = new TransactionResponse(tx.getId(), tx.getReference(), tx.getType().name(),
                tx.getStatus().name(), system.getId(), target.getId(), req.amount(), currency, tx.getCreatedAt());
        finish(ctx, response, system.getId(), target.getId());
        return response;
    }

    /** Locks the two accounts in ascending id order and returns them keyed by id. */
    private Map<Long, Account> lockAccounts(long a, long b) {
        List<Account> locked = accounts.lockAllByIdOrdered(List.of(a, b));
        if (locked.size() != 2) {
            throw ApiException.notFound("ACCOUNT_NOT_FOUND", "One of the accounts does not exist");
        }
        return locked.stream().collect(Collectors.toMap(Account::getId, Function.identity()));
    }

    private void requireActive(Account account) {
        if (account.getStatus() != AccountStatus.ACTIVE) {
            throw ApiException.unprocessable("ACCOUNT_NOT_ACTIVE", "Account " + account.getId() + " is " + account.getStatus());
        }
    }

    /** Appends one ledger entry and moves the account balance (balance = credits - debits). */
    private void post(LedgerTransaction tx, Account account, Direction direction, long amount) {
        long newBalance = direction == Direction.CREDIT
                ? Math.addExact(account.getBalance(), amount)
                : Math.subtractExact(account.getBalance(), amount);
        account.setBalance(newBalance); // managed entity: written on flush
        entries.save(new LedgerEntry(tx.getId(), account.getId(), direction, amount, newBalance));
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
