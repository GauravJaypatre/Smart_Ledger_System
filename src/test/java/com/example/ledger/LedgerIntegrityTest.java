package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import com.example.ledger.auth.AuthUser;
import com.example.ledger.recon.ReconciliationResult;
import com.example.ledger.recon.ReconciliationService;
import com.example.ledger.transfer.TransferRequest;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class LedgerIntegrityTest extends AbstractIntegrationTest {

    @Test
    void runtimeUserCannotDirectlyInsertUpdateOrDeleteLedgerEntries() {
        AuthUser alice = newUser();
        long account = newAccount(alice, 1_000);
        Long entryId = jdbc.queryForObject(
                "SELECT id FROM ledger_entries WHERE account_id = ? ORDER BY id LIMIT 1", Long.class, account);
        Long txId = jdbc.queryForObject(
                "SELECT transaction_id FROM ledger_entries WHERE id = ?", Long.class, entryId);

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO ledger_entries (transaction_id, account_id, direction, amount, balance_after) "
                        + "VALUES (?, ?, 'DEBIT', 100, 900)", txId, account))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("INSERT command denied");

        assertThatThrownBy(() -> jdbc.update("UPDATE ledger_entries SET amount = 1 WHERE id = ?", entryId))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("UPDATE command denied");

        assertThatThrownBy(() -> jdbc.update("DELETE FROM ledger_entries WHERE id = ?", entryId))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("DELETE command denied");
    }

    @Test
    void runtimeUserRespectsLeastPrivilegeOnAuditTransactionsUsersAccountsAndStatementJobs() {
        AuthUser alice = newUser();
        long account = newAccount(alice, 500);
        Long txId = jdbc.queryForObject(
                "SELECT transaction_id FROM ledger_entries WHERE account_id = ? ORDER BY id LIMIT 1", Long.class, account);

        assertThatThrownBy(() -> jdbc.update("UPDATE audit_log SET action = 'TAMPERED' WHERE actor_id = ?", alice.userId()))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("UPDATE command denied");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM audit_log WHERE actor_id = ?", alice.userId()))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("DELETE command denied");

        assertThatThrownBy(() -> jdbc.update("UPDATE transactions SET status = 'COMPLETED' WHERE id = ?", txId))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("UPDATE command denied");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM transactions WHERE id = ?", txId))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("DELETE command denied");

        assertThatThrownBy(() -> jdbc.update("DELETE FROM users WHERE id = ?", alice.userId()))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("DELETE command denied");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM accounts WHERE id = ?", account))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("DELETE command denied");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM statement_jobs WHERE requested_by = ?", alice.userId()))
                .isInstanceOf(DataAccessException.class)
                .rootCause()
                .hasMessageContaining("DELETE command denied");
    }

    @Test
    void ledgerEntriesCannotBeUpdatedOrDeletedEvenByMigratorTriggers() throws Exception {
        AuthUser alice = newUser();
        long account = newAccount(alice, 1_000);
        Long entryId = jdbc.queryForObject(
                "SELECT id FROM ledger_entries WHERE account_id = ? ORDER BY id LIMIT 1", Long.class, account);

        try (Connection conn = openMigratorConnection()) {
            try (PreparedStatement upd = conn.prepareStatement("UPDATE ledger_entries SET amount = 1 WHERE id = ?")) {
                upd.setLong(1, entryId);
                assertThatThrownBy(upd::executeUpdate)
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("append-only");
            }
            try (PreparedStatement del = conn.prepareStatement("DELETE FROM ledger_entries WHERE id = ?")) {
                del.setLong(1, entryId);
                assertThatThrownBy(del::executeUpdate)
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("append-only");
            }
        }
    }

    @Test
    void reconciliationPassesAfterNormalActivity() {
        AuthUser alice = newUser();
        AuthUser bob = newUser();
        long a = newAccount(alice, 5_000);
        long b = newAccount(bob, 5_000);
        payments.transfer(alice, UUID.randomUUID().toString(), new TransferRequest(a, b, 1_250, "INR"));
        payments.transfer(bob, UUID.randomUUID().toString(), new TransferRequest(b, a, 300, "INR"));

        ReconciliationResult result = reconciliation.run();
        assertThat(result.ok()).isTrue();
        assertThat(result.totalDebits()).isEqualTo(result.totalCredits());
    }

    @Test
    void reconciliationDetectsATamperedBalance() {
        AuthUser alice = newUser();
        long account = newAccount(alice, 2_000);
        try {
            // Simulate corruption: a balance changed outside the ledger.
            jdbc.update("UPDATE accounts SET balance = balance + 1 WHERE id = ?", account);

            ReconciliationResult result = reconciliation.run();
            assertThat(result.ok()).isFalse();
            assertThat(result.mismatchedAccountIds()).contains(account);
        } finally {
            jdbc.update("UPDATE accounts SET balance = balance - 1 WHERE id = ?", account);
        }
        assertThat(reconciliation.run().ok()).isTrue();
    }

    @Test
    void reconciliationDetectsZeroEntrySingleEntryUnequalAndDuplicateEntryAnomaliesInIsolatedSchema() throws Exception {
        String rootUrl = "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306)
                + "/?useUnicode=true&characterEncoding=utf8&connectionTimeZone=UTC"
                + "&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true";
        String schema = "recon_fixture_" + UUID.randomUUID().toString().replace("-", "");

        try (Connection root = DriverManager.getConnection(rootUrl, "root", "root-test");
             Statement st = root.createStatement()) {
            st.execute("CREATE DATABASE `" + schema + "`");
            st.execute("CREATE TABLE `" + schema + "`.accounts (id BIGINT PRIMARY KEY, balance BIGINT NOT NULL)");
            st.execute("CREATE TABLE `" + schema + "`.transactions (id BIGINT PRIMARY KEY, status VARCHAR(16) NOT NULL)");
            st.execute("CREATE TABLE `" + schema + "`.ledger_entries ("
                    + "id BIGINT PRIMARY KEY, transaction_id BIGINT NOT NULL, account_id BIGINT NOT NULL, "
                    + "direction VARCHAR(8) NOT NULL, amount BIGINT NOT NULL)");

            st.execute("INSERT INTO `" + schema + "`.accounts VALUES (1, 1000), (2, 1000)");
            // Tx 10: COMPLETED with zero entries
            // Tx 11: only one DEBIT entry
            // Tx 12: DEBIT 500, CREDIT 400 (unequal amounts)
            // Tx 13: 4 entries (unexpected duplicate pair)
            st.execute("INSERT INTO `" + schema + "`.transactions VALUES "
                    + "(10, 'COMPLETED'), (11, 'COMPLETED'), (12, 'COMPLETED'), (13, 'COMPLETED')");
            st.execute("INSERT INTO `" + schema + "`.ledger_entries VALUES "
                    + "(1, 11, 1, 'DEBIT', 100), "
                    + "(2, 12, 1, 'DEBIT', 500), (3, 12, 2, 'CREDIT', 400), "
                    + "(4, 13, 1, 'DEBIT', 100), (5, 13, 2, 'CREDIT', 100), "
                    + "(6, 13, 1, 'DEBIT', 100), (7, 13, 2, 'CREDIT', 100)");

            String fixtureUrl = "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306)
                    + "/" + schema + "?useUnicode=true&characterEncoding=utf8&connectionTimeZone=UTC"
                    + "&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true";
            ReconciliationService isolatedRecon = new ReconciliationService(
                    new JdbcTemplate(new DriverManagerDataSource(fixtureUrl, "root", "root-test")));

            ReconciliationResult res = isolatedRecon.run();
            assertThat(res.ok()).isFalse();
            assertThat(res.unbalancedTransactionIds()).containsExactly(10L, 11L, 12L, 13L);
            assertThat(res.mismatchedAccountIds()).containsExactly(1L, 2L);
            assertThat(res.totalDebits()).isEqualTo(800L);
            assertThat(res.totalCredits()).isEqualTo(600L);
        } finally {
            try (Connection root = DriverManager.getConnection(rootUrl, "root", "root-test");
                 Statement st = root.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS `" + schema + "`");
            }
        }
    }
}
