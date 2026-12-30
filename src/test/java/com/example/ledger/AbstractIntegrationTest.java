package com.example.ledger;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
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
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Starts one real MySQL 8.4 (InnoDB) and one real Redis 7 (shared by every test class) and boots the full application.
 * Requires Docker. Flyway runs with ledger_migrator privileges and the runtime datasource uses ledger_app privileges,
 * matching the production least-privilege database setup.
 */
@SpringBootTest
public abstract class AbstractIntegrationTest {

    static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"))
            .withDatabaseName("ledger")
            .withUsername("root")
            .withPassword("root-test")
            .withEnv("MYSQL_ROOT_HOST", "%")
            .withCommand(
                    "--character-set-server=utf8mb4",
                    "--collation-server=utf8mb4_0900_ai_ci",
                    "--default-time-zone=+00:00",
                    "--innodb-rollback-on-timeout=ON",
                    "--log-bin-trust-function-creators=1")
            .withInitScript("test-mysql-init.sql");

    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    static {
        MYSQL.start();
        REDIS.start();
    }

    protected static String mysqlJdbcUrl() {
        return "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306)
                + "/ledger?useUnicode=true&characterEncoding=utf8"
                + "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&preserveInstants=true"
                + "&sslMode=DISABLED&allowPublicKeyRetrieval=true";
    }

    protected static Connection openMigratorConnection() throws SQLException {
        return DriverManager.getConnection(mysqlJdbcUrl(), "ledger_migrator", "ledger-migrator-test");
    }

    protected static Connection openRuntimeConnection() throws SQLException {
        return DriverManager.getConnection(mysqlJdbcUrl(), "ledger_app", "ledger-app-test");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", AbstractIntegrationTest::mysqlJdbcUrl);
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.username", () -> "ledger_app");
        registry.add("spring.datasource.password", () -> "ledger-app-test");
        registry.add("spring.flyway.user", () -> "ledger_migrator");
        registry.add("spring.flyway.password", () -> "ledger-migrator-test");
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
