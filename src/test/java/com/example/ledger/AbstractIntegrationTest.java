package com.example.ledger;

import java.util.UUID;

import com.example.ledger.account.Account;
import com.example.ledger.account.AccountRepository;
import com.example.ledger.auth.AuthUser;
import com.example.ledger.auth.Role;
import com.example.ledger.auth.User;
import com.example.ledger.auth.UserRepository;
import com.example.ledger.recon.ReconciliationService;
import com.example.ledger.transfer.DepositRequest;
import com.example.ledger.transfer.PaymentFacade;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Starts one real PostgreSQL and one real Redis (shared by every test class) and boots the full application.
 * Requires Docker. Tests call the services directly, so no HTTP or JWT is involved.
 */
@SpringBootTest
public abstract class AbstractIntegrationTest {

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("app.jwt.secret", () -> "dGVzdC1zZWNyZXQtdGVzdC1zZWNyZXQtdGVzdC0xMjM0NTY3");
        registry.add("app.reconciliation.enabled", () -> "false");
    }

    @Autowired
    protected UserRepository users;
    @Autowired
    protected AccountRepository accounts;
    @Autowired
    protected PaymentFacade payments;
    @Autowired
    protected ReconciliationService reconciliation;
    @Autowired
    protected JdbcTemplate jdbc;

    protected AuthUser newUser() {
        String email = "user-" + UUID.randomUUID() + "@test.com";
        User user = users.save(new User(email, "not-a-real-hash", Role.USER));
        return new AuthUser(user.getId(), user.getEmail(), Role.USER);
    }

    /** Opens an INR account for the user and deposits openingDeposit (minor units) into it. */
    protected long newAccount(AuthUser user, long openingDeposit) {
        Account account = accounts.save(Account.customer(user.userId(), "INR"));
        if (openingDeposit > 0) {
            payments.deposit(user, account.getId(), UUID.randomUUID().toString(), new DepositRequest(openingDeposit));
        }
        return account.getId();
    }

    protected long balanceOf(long accountId) {
        Long balance = jdbc.queryForObject("SELECT balance FROM accounts WHERE id = ?", Long.class, accountId);
        return balance == null ? 0L : balance;
    }

    protected long countEntries(long accountId) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM ledger_entries WHERE account_id = ?", Long.class, accountId);
        return count == null ? 0L : count;
    }
}
