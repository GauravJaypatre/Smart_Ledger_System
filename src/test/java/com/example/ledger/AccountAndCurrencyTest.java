package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import com.example.ledger.account.Account;
import com.example.ledger.account.AccountResponse;
import com.example.ledger.account.AccountService;
import com.example.ledger.auth.AuthUser;
import com.example.ledger.common.ApiException;
import com.example.ledger.transfer.DepositRequest;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;

class AccountAndCurrencyTest extends AbstractIntegrationTest {

    @Autowired
    private AccountService accountService;

    @Test
    void supportsMultipleCustomerAccountsPerCurrencyAndAllSupportedCurrencies() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();

        AccountResponse inr1 = accountService.open(alice, "INR");
        AccountResponse inr2 = accountService.open(alice, "INR");
        AccountResponse usd = accountService.open(bob, "USD");
        AccountResponse eur = accountService.open(bob, "EUR");

        assertThat(inr1.id()).isNotEqualTo(inr2.id());
        assertThat(usd.currency()).isEqualTo("USD");
        assertThat(eur.currency()).isEqualTo("EUR");
        assertThat(reconciliation.run().ok()).isTrue();
    }

    @Test
    void systemAccountUniquenessIsEnforcedByGeneratedColumnIndex() {
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO accounts (user_id, currency, type, status) VALUES (NULL, 'INR', 'SYSTEM', 'ACTIVE')"))
                .isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void negativeCustomerBalanceIsRejectedByCheckConstraintWhileSystemCanGoNegative() {
        AuthUser alice = newUser();
        long customerId = newAccount(alice, 500);

        assertThatThrownBy(() -> jdbc.update("UPDATE accounts SET balance = -1 WHERE id = ?", customerId))
                .isInstanceOf(DataAccessException.class);

        Long systemBalance = jdbc.queryForObject(
                "SELECT balance FROM accounts WHERE type = 'SYSTEM' AND currency = 'INR'", Long.class);
        assertThat(systemBalance).isNegative();
    }

    @Test
    void unsupportedCurrencyIsRejected() {
        AuthUser alice = newUser();
        assertThatThrownBy(() -> accountService.open(alice, "GBP"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> {
                    ApiException api = (ApiException) e;
                    assertThat(api.getCode()).isEqualTo("UNSUPPORTED_CURRENCY");
                    assertThat(api.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                });
    }

    @Test
    void balanceOverflowRollsBackCleanlyWithoutCorruptingAccount() {
        AuthUser alice = newUser();
        long accountId = newAccount(alice, 1_000);
        Account account = accounts.findById(accountId).orElseThrow();
        long entriesBefore = countEntries(accountId);

        jdbc.update("UPDATE accounts SET balance = ? WHERE id = ?", Long.MAX_VALUE - 10, account.getId());
        try {
            assertThatThrownBy(() -> payments.deposit(
                    alice, accountId, UUID.randomUUID().toString(), new DepositRequest(100)))
                    .isInstanceOf(ArithmeticException.class);

            assertThat(balanceOf(accountId)).isEqualTo(Long.MAX_VALUE - 10);
            assertThat(countEntries(accountId)).isEqualTo(entriesBefore);
        } finally {
            jdbc.update("UPDATE accounts SET balance = 1000 WHERE id = ?", accountId);
        }
    }
}
