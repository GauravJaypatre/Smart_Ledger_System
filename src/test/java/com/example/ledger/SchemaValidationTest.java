package com.example.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * Boots the application with Hibernate schema validation ON: every entity must match the Flyway-created
 * tables (names, columns, types). If you change an entity or a migration and they drift apart, this fails.
 */
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=validate")
class SchemaValidationTest extends AbstractIntegrationTest {

    @Test
    void entitiesMatchTheFlywaySchema() {
        assertThat(accounts.count()).isGreaterThanOrEqualTo(3); // the 3 seeded system accounts
    }
}
