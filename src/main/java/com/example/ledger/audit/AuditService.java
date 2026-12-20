package com.example.ledger.audit;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Writes the audit trail. Uses JdbcTemplate so that, when called inside a business transaction,
 * the audit row commits or rolls back together with the operation it describes.
 */
@Service
public class AuditService {

    private final JdbcTemplate jdbc;

    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(Long actorId, String action, String entity, Long entityId, String details) {
        jdbc.update("INSERT INTO audit_log (actor_id, action, entity, entity_id, details) VALUES (?, ?, ?, ?, ?)",
                actorId, action, entity, entityId, details);
    }
}
